package com.btrelay.app.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.btrelay.app.model.BtDeviceInfo
import com.btrelay.app.model.BtProfileBadge

class BluetoothHub(
    private val context: Context,
    private val onDevicesUpdated: (List<BtDeviceInfo>) -> Unit,
    private val onScanningChanged: (Boolean) -> Unit,
    private val onSinkProxyChanged: (Boolean) -> Unit,
    private val onDiscoverableChanged: (Boolean) -> Unit = {},
    private val onMessage: (String) -> Unit
) {
    companion object {
        private const val PROFILE_A2DP_SINK = 11 // Hidden BluetoothProfile.A2DP_SINK
        private const val PROFILE_LE_AUDIO = 22  // BluetoothProfile.LE_AUDIO (API 33+)
        const val ACTION_AUDIO_SHARING_SETTINGS = "com.android.settings.BLUETOOTH_AUDIO_SHARING_SETTINGS"
        const val SAMSUNG_DUAL_AUDIO_PKG = "com.android.settings"
        const val SAMSUNG_DUAL_AUDIO_CLS = "com.samsung.android.settings.bluetooth.BluetoothDualPlaySettings"
    }

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private var a2dpProxy: BluetoothA2dp? = null
    private var a2dpSinkProxy: BluetoothProfile? = null
    private var leAudioProxy: BluetoothProfile? = null
    private var receiverRegistered = false

    private val discoveredDevices = LinkedHashMap<String, BtDeviceInfo>()

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.A2DP -> {
                    a2dpProxy = proxy as? BluetoothA2dp
                    refreshDevices()
                }
                PROFILE_A2DP_SINK -> {
                    a2dpSinkProxy = proxy
                    onSinkProxyChanged(true)
                    refreshDevices()
                }
                PROFILE_LE_AUDIO -> {
                    leAudioProxy = proxy
                    refreshDevices()
                }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpProxy = null
                PROFILE_A2DP_SINK -> {
                    a2dpSinkProxy = null
                    onSinkProxyChanged(false)
                }
                PROFILE_LE_AUDIO -> leAudioProxy = null
            }
            refreshDevices()
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    if (!hasConnectPermission()) return
                    val device = extractDevice(intent) ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                        .takeIf { it != Short.MIN_VALUE }?.toInt()
                    val info = toDeviceInfo(device, rssi)
                    if (info.address.isNotBlank()) {
                        discoveredDevices[info.address] = info
                        refreshDevices()
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> onScanningChanged(true)
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> onScanningChanged(false)
                BluetoothAdapter.ACTION_SCAN_MODE_CHANGED -> {
                    val mode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, BluetoothAdapter.SCAN_MODE_NONE)
                    onDiscoverableChanged(mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (btState == BluetoothAdapter.STATE_ON) {
                        bindProfiles()
                    } else if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
                        a2dpProxy = null
                        a2dpSinkProxy = null
                        leAudioProxy = null
                        onSinkProxyChanged(false)
                        onDiscoverableChanged(false)
                    }
                    refreshDevices()
                    onDiscoverableChanged(isDiscoverable())
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> refreshDevices()
            }
        }
    }

    fun start() {
        registerReceiverIfNeeded()
        bindProfiles()
        refreshDevices()
        onDiscoverableChanged(isDiscoverable())
    }

    fun stop() {
        stopScan()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(btReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        val btAdapter = adapter
        if (btAdapter != null) {
            a2dpProxy?.let { runCatching { btAdapter.closeProfileProxy(BluetoothProfile.A2DP, it) } }
            a2dpSinkProxy?.let { runCatching { btAdapter.closeProfileProxy(PROFILE_A2DP_SINK, it) } }
            leAudioProxy?.let { runCatching { btAdapter.closeProfileProxy(PROFILE_LE_AUDIO, it) } }
        }
        a2dpProxy = null
        a2dpSinkProxy = null
        leAudioProxy = null
    }

    fun isSinkProxyBound(): Boolean = a2dpSinkProxy != null

    fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun isDiscoverable(): Boolean {
        val btAdapter = adapter ?: return false
        if (!btAdapter.isEnabled || !hasConnectPermission()) return false
        return runCatching {
            btAdapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun requestDiscoverable(durationSeconds: Int = 300) {
        val btAdapter = adapter
        if (btAdapter == null) {
            onMessage("Bluetooth adapter unavailable on this device.")
            return
        }
        if (!btAdapter.isEnabled) {
            onMessage("Turn on Bluetooth first.")
            openBluetoothSettings()
            return
        }
        // Privileged priv-app install can switch scan mode directly without a system dialog.
        val hasPriv = ContextCompat.checkSelfPermission(
            context,
            "android.permission.BLUETOOTH_PRIVILEGED"
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPriv && tryPrivilegedDiscoverable(btAdapter)) {
            onDiscoverableChanged(true)
            onMessage("Phone is now discoverable to TV/projector over Bluetooth.")
            return
        }
        if (!hasAdvertisePermission()) {
            onMessage("Grant Bluetooth Advertise permission (Nearby devices) to become visible to TV.")
            openBluetoothSettings()
            return
        }
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, durationSeconds.coerceIn(60, 3600))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            onMessage("Could not open discoverability dialog: ${it.message}. Opening Bluetooth settings.")
            openBluetoothSettings()
        }
    }

    private fun tryPrivilegedDiscoverable(btAdapter: BluetoothAdapter): Boolean {
        return runCatching {
            val method = btAdapter.javaClass.getMethod("setScanMode", Int::class.javaPrimitiveType)
            when (val res = method.invoke(btAdapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)) {
                is Boolean -> res
                is Int -> res == 0 // BluetoothStatusCodes.SUCCESS
                else -> false
            }
        }.getOrDefault(false)
    }

    fun bindProfiles() {
        val btAdapter = adapter ?: return
        if (!btAdapter.isEnabled) return
        runCatching { btAdapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP) }
        // A2DP Sink succeeds only when enabled on the ROM (e.g., custom ROM / automotive / rooted prop).
        runCatching { btAdapter.getProfileProxy(context, profileListener, PROFILE_A2DP_SINK) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { btAdapter.getProfileProxy(context, profileListener, PROFILE_LE_AUDIO) }
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        val btAdapter = adapter
        if (btAdapter == null) {
            onMessage("Bluetooth adapter unavailable on this device.")
            return
        }
        if (!btAdapter.isEnabled) {
            onMessage("Turn on Bluetooth first.")
            openBluetoothSettings()
            return
        }
        if (!hasScanPermission() || !hasConnectPermission()) {
            onMessage("Bluetooth Scan & Connect permissions are required.")
            return
        }
        discoveredDevices.clear()
        runCatching {
            if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
            val started = btAdapter.startDiscovery()
            if (!started) {
                onMessage("Could not start Bluetooth scan.")
            } else {
                onScanningChanged(true)
            }
        }.onFailure {
            onMessage("Scan error: ${it.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!hasScanPermission()) return
        runCatching {
            if (adapter?.isDiscovering == true) adapter?.cancelDiscovery()
        }
        onScanningChanged(false)
    }

    @SuppressLint("MissingPermission")
    fun refreshDevices() {
        val btAdapter = adapter
        if (btAdapter == null || !hasConnectPermission()) {
            onDevicesUpdated(emptyList())
            return
        }

        val combined = LinkedHashMap<String, BtDeviceInfo>()
        runCatching {
            btAdapter.bondedDevices.orEmpty().forEach { device ->
                val info = toDeviceInfo(device, discoveredDevices[device.address]?.rssi)
                combined[device.address] = info
            }
        }
        discoveredDevices.forEach { (addr, info) ->
            if (!combined.containsKey(addr)) {
                combined[addr] = info
            }
        }

        val sorted = combined.values.sortedWith(
            compareByDescending<BtDeviceInfo> { it.isActiveA2dp }
                .thenByDescending { it.isConnected }
                .thenByDescending { it.isBonded }
                .thenBy { it.name.lowercase() }
        )
        onDevicesUpdated(sorted)
    }

    @SuppressLint("MissingPermission")
    fun tryConnectAudioDevice(address: String) {
        val btAdapter = adapter ?: return
        if (!hasConnectPermission()) {
            onMessage("Grant Bluetooth Connect permission first.")
            return
        }
        val device = runCatching { btAdapter.getRemoteDevice(address) }.getOrNull() ?: return
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            val initiated = runCatching { device.createBond() }.getOrDefault(false)
            onMessage(
                if (initiated) "Pairing requested with ${device.name ?: address}..."
                else "Open Bluetooth settings to pair ${device.name ?: address}."
            )
            if (!initiated) openBluetoothSettings()
            return
        }

        val proxy = a2dpProxy
        if (proxy != null) {
            // Hidden API connect() succeeds on privileged/system installs; on stock Android it throws SecurityException.
            val invoked = runCatching {
                val method = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                method.invoke(proxy, device) as? Boolean ?: false
            }
            if (invoked.isSuccess && invoked.getOrDefault(false)) {
                onMessage("Connecting audio output to ${device.name ?: address}...")
                return
            }
        }
        onMessage("Stock Android restricts direct A2DP connect for apps. Opening Bluetooth settings to switch/connect ${device.name ?: address}.")
        openBluetoothSettings()
    }

    @SuppressLint("MissingPermission")
    fun tryConnectA2dpSink(address: String) {
        val sink = a2dpSinkProxy
        val btAdapter = adapter
        if (sink == null || btAdapter == null) {
            onMessage("A2DP Sink profile is not active on this ROM. Check System/Root tab.")
            return
        }
        if (!hasConnectPermission()) return
        val device = runCatching { btAdapter.getRemoteDevice(address) }.getOrNull() ?: return
        val invoked = runCatching {
            val method = sink.javaClass.getMethod("connect", BluetoothDevice::class.java)
            method.invoke(sink, device) as? Boolean ?: false
        }
        if (invoked.isSuccess && invoked.getOrDefault(false)) {
            onMessage("Requested A2DP Sink connection from ${device.name ?: address}.")
        } else {
            onMessage("Direct A2DP Sink connect requires privileged permission (BLUETOOTH_PRIVILEGED).")
        }
    }

    fun openBluetoothSettings() {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun openAudioSharingSettings() {
        val sharingIntent = Intent(ACTION_AUDIO_SHARING_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (sharingIntent.resolveActivity(context.packageManager) != null) {
            runCatching { context.startActivity(sharingIntent) }
            return
        }
        onMessage("Native Audio Sharing (Auracast) screen not present on this ROM. Opening Bluetooth settings.")
        openBluetoothSettings()
    }

    fun openDualAudioSettings() {
        val dualIntent = Intent().setClassName(SAMSUNG_DUAL_AUDIO_PKG, SAMSUNG_DUAL_AUDIO_CLS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (dualIntent.resolveActivity(context.packageManager) != null) {
            runCatching { context.startActivity(dualIntent) }
            return
        }
        openBluetoothSettings()
    }

    @SuppressLint("MissingPermission")
    private fun toDeviceInfo(device: BluetoothDevice, rssi: Int?): BtDeviceInfo {
        val addr = device.address ?: ""
        val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Unknown Device"
        val isBonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

        val a2dpConnected = a2dpProxy?.let { proxy ->
            runCatching { proxy.connectedDevices.any { it.address == addr } }.getOrDefault(false)
        } ?: false

        val leAudioConnected = leAudioProxy?.let { proxy ->
            runCatching { proxy.connectedDevices.any { it.address == addr } }.getOrDefault(false)
        } ?: false

        val isActiveA2dp = a2dpProxy?.let { proxy ->
            runCatching {
                val activeMethod = proxy.javaClass.getMethod("getActiveDevice")
                val activeDev = activeMethod.invoke(proxy) as? BluetoothDevice
                activeDev?.address == addr
            }.getOrDefault(false)
        } ?: false

        val isConnected = a2dpConnected || leAudioConnected || isDeviceConnectedReflective(device)

        val badge = when {
            leAudioConnected -> BtProfileBadge.LE_AUDIO
            isTvOrVideo(device) -> BtProfileBadge.TV_OR_VIDEO
            isHeadset(device) -> BtProfileBadge.HEADSET
            isAudioClass(device) -> BtProfileBadge.CLASSIC_AUDIO
            else -> BtProfileBadge.OTHER
        }

        return BtDeviceInfo(
            name = name,
            address = addr,
            isBonded = isBonded,
            isConnected = isConnected,
            isActiveA2dp = isActiveA2dp,
            badge = badge,
            rssi = rssi
        )
    }

    private fun isDeviceConnectedReflective(device: BluetoothDevice): Boolean {
        return runCatching {
            val method = device.javaClass.getMethod("isConnected")
            method.invoke(device) as? Boolean ?: false
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun isAudioClass(device: BluetoothDevice): Boolean {
        val btClass = runCatching { device.bluetoothClass }.getOrNull() ?: return false
        return btClass.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
    }

    @SuppressLint("MissingPermission")
    private fun isHeadset(device: BluetoothDevice): Boolean {
        val devClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull() ?: return false
        return devClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ||
            devClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
            devClass == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE
    }

    @SuppressLint("MissingPermission")
    private fun isTvOrVideo(device: BluetoothDevice): Boolean {
        val devClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull() ?: return false
        return devClass == BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER ||
            devClass == BluetoothClass.Device.AUDIO_VIDEO_SET_TOP_BOX ||
            devClass == BluetoothClass.Device.AUDIO_VIDEO_VIDEO_MONITOR
    }

    @Suppress("DEPRECATION")
    private fun extractDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(context, btReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
    }
}
