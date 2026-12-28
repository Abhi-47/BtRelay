package com.btrelay.app.system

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
            bapBroadcastSourceProp = RootShell.getSystemProperty("bluetooth.profile.bap.broadcast.source.enabled", "unset"),
            bapBroadcastAssistProp = RootShell.getSystemProperty("bluetooth.profile.bap.broadcast.assist.enabled", "unset"),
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
