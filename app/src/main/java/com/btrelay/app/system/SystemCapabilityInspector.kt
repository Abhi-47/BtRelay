package com.btrelay.app.system

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.btrelay.app.bt.BluetoothHub
import com.btrelay.app.model.SystemCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

class SystemCapabilityInspector(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun inspect(
        adapter: BluetoothAdapter?,
        a2dpSinkProxyBound: Boolean,
        checkRoot: Boolean = true
    ): SystemCapabilities {
        val hasBtPriv = ContextCompat.checkSelfPermission(
            context,
            "android.permission.BLUETOOTH_PRIVILEGED"
        ) == PackageManager.PERMISSION_GRANTED

        val leAudioSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && adapter != null) {
            runCatching { adapter.isLeAudioSupported == BluetoothStatusCodes.FEATURE_SUPPORTED }
                .getOrDefault(false)
        } else {
            false
        }

        val leBroadcastSource = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && adapter != null) {
            runCatching { adapter.isLeAudioBroadcastSourceSupported == BluetoothStatusCodes.FEATURE_SUPPORTED }
                .getOrDefault(false)
        } else {
            false
        }

        val leBroadcastAssist = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && adapter != null) {
            runCatching { adapter.isLeAudioBroadcastAssistantSupported == BluetoothStatusCodes.FEATURE_SUPPORTED }
                .getOrDefault(false)
        } else {
            false
        }

        val pm = context.packageManager
        val canAudioSharing = Intent(BluetoothHub.ACTION_AUDIO_SHARING_SETTINGS).resolveActivity(pm) != null
        val canDualAudio = Intent().setClassName(
            BluetoothHub.SAMSUNG_DUAL_AUDIO_PKG,
            BluetoothHub.SAMSUNG_DUAL_AUDIO_CLS
        ).resolveActivity(pm) != null

        val hasConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED

        val localBtName = if (adapter != null && hasConnect) {
            runCatching { adapter.name }.getOrNull().orEmpty()
        } else {
            ""
        }

        val scanMode = if (adapter != null && adapter.isEnabled && hasConnect) {
            runCatching { adapter.scanMode }.getOrDefault(BluetoothAdapter.SCAN_MODE_NONE)
        } else {
            BluetoothAdapter.SCAN_MODE_NONE
        }
        val scanModeLabel = when (scanMode) {
            BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> "Discoverable"
            BluetoothAdapter.SCAN_MODE_CONNECTABLE -> "Hidden (Connectable)"
            BluetoothAdapter.SCAN_MODE_NONE -> if (adapter?.isEnabled == true) "None" else "BT Off"
            else -> "Unknown"
        }

        return SystemCapabilities(
            apiLevel = Build.VERSION.SDK_INT,
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            hasRoot = if (checkRoot) RootShell.isRootAvailable() else false,
            hasBtPrivileged = hasBtPriv,
            isBluetoothEnabled = adapter?.isEnabled == true,
            isLeAudioSupported = leAudioSupported,
            isLeBroadcastSourceSupported = leBroadcastSource,
            isLeBroadcastAssistSupported = leBroadcastAssist,
            a2dpSinkProp = RootShell.getSystemProperty("bluetooth.profile.a2dp.sink.enabled", "unset"),
            avrcpControllerProp = RootShell.getSystemProperty("bluetooth.profile.avrcp.controller.enabled", "unset"),
            avrcpTargetProp = RootShell.getSystemProperty("bluetooth.profile.avrcp.target.enabled", "unset"),
            classOfDeviceProp = RootShell.getSystemProperty("bluetooth.device.class_of_device", "unset"),
            bapBroadcastSourceProp = RootShell.getSystemProperty("bluetooth.profile.bap.broadcast.source.enabled", "unset"),
            bapBroadcastAssistProp = RootShell.getSystemProperty("bluetooth.profile.bap.broadcast.assist.enabled", "unset"),
            localBtName = localBtName,
            btScanModeLabel = scanModeLabel,
            isBtDiscoverable = scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE,
            canOpenAudioSharingSettings = canAudioSharing,
            canOpenDualAudioSettings = canDualAudio,
            a2dpSinkProxyBound = a2dpSinkProxyBound,
            localIpAddress = getLocalIpv4Address()
        )
    }

    fun getLocalIpv4Address(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val prio = when {
                    ni.name.startsWith("wlan") -> 0
                    ni.name.startsWith("eth") -> 1
                    ni.name.startsWith("ap") || ni.name.startsWith("swlan") -> 2
                    else -> 3
                }
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        addr.hostAddress?.let { candidates.add(prio to it) }
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second ?: "No Wi-Fi IP"
        }.getOrDefault("No Wi-Fi IP")
    }
}
