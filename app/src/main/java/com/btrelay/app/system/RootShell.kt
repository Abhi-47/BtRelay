package com.btrelay.app.system

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object RootShell {
    data class ShellResult(val exitCode: Int, val output: String) {
        val isSuccess: Boolean get() = exitCode == 0
    }

    fun getSystemProperty(key: String, default: String = "unset"): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            val value = method.invoke(null, key, default) as? String
            if (value.isNullOrBlank()) default else value
        }.getOrDefault(default)
    }

    fun isRootAvailable(): Boolean {
        val result = execRoot("id", timeoutSeconds = 3)
        return result.isSuccess && result.output.contains("uid=0")
    }

    fun execRoot(command: String, timeoutSeconds: Long = 8): ShellResult {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return ShellResult(-1, "Command timed out after ${timeoutSeconds}s")
            }
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }.trim()
            ShellResult(process.exitValue(), output)
        } catch (e: Exception) {
            ShellResult(-1, e.message ?: "su not available")
        }
    }

    private const val RESETPROP_SETUP =
        "if command -v resetprop >/dev/null 2>&1; then RP=resetprop; " +
            "elif [ -x /data/adb/magisk/magisk ]; then RP='/data/adb/magisk/magisk resetprop'; " +
            "elif [ -x /data/adb/ksu/bin/resetprop ]; then RP=/data/adb/ksu/bin/resetprop; " +
            "elif [ -x /data/adb/ap/bin/resetprop ]; then RP=/data/adb/ap/bin/resetprop; " +
            "else RP=''; fi; "

    private const val RESTART_BT =
        "svc bluetooth disable >/dev/null 2>&1 || true; sleep 2; svc bluetooth enable >/dev/null 2>&1 || true; "

    /**
     * Switches phone into TV Sink Mode (receives Bluetooth audio as Headphones 36,4,24).
     * Disables a2dp.source to avoid Qualcomm btaudio_offload_aidl deadlocks with a2dp.sink.
     */
    fun buildEnableTvSinkOnlyCommand(): String {
        return RESETPROP_SETUP +
            "if [ -n \"\$RP\" ]; then " +
            "\$RP -n bluetooth.profile.a2dp.sink.enabled true; " +
            "\$RP -n bluetooth.profile.avrcp.controller.enabled true; " +
            "\$RP -n bluetooth.profile.a2dp.source.enabled false; " +
            "\$RP -n bluetooth.profile.avrcp.target.enabled true; " +
            "\$RP -n bluetooth.device.class_of_device 36,4,24; " +
            "else " +
            "setprop bluetooth.profile.a2dp.sink.enabled true; " +
            "setprop bluetooth.profile.avrcp.controller.enabled true; " +
            "setprop bluetooth.profile.a2dp.source.enabled false; " +
            "setprop bluetooth.device.class_of_device 36,4,24; " +
            "fi; " +
            RESTART_BT +
            "echo \"TV Sink Mode active: a2dp.sink=\$(getprop bluetooth.profile.a2dp.sink.enabled), a2dp.source=\$(getprop bluetooth.profile.a2dp.source.enabled), CoD=\$(getprop bluetooth.device.class_of_device)\""
    }

    /**
     * Restores normal smartphone Bluetooth defaults so regular headphones and video playback
     * work smoothly without A2DP offload stalls.
     */
    fun buildRestoreNormalBtModeCommand(): String {
        return RESETPROP_SETUP +
            "if [ -n \"\$RP\" ]; then " +
            "\$RP -n bluetooth.profile.a2dp.sink.enabled false; " +
            "\$RP -n bluetooth.profile.avrcp.controller.enabled false; " +
            "\$RP -n bluetooth.profile.bap.broadcast.source.enabled false; " +
            "\$RP -n bluetooth.profile.bap.broadcast.assist.enabled false; " +
            "\$RP -n bluetooth.profile.a2dp.source.enabled true; " +
            "\$RP -n bluetooth.profile.avrcp.target.enabled true; " +
            "\$RP -n bluetooth.device.class_of_device 90,2,12; " +
            "else " +
            "setprop bluetooth.profile.a2dp.sink.enabled false; " +
            "setprop bluetooth.profile.avrcp.controller.enabled false; " +
            "setprop bluetooth.profile.a2dp.source.enabled true; " +
            "setprop bluetooth.device.class_of_device 90,2,12; " +
            "fi; " +
            RESTART_BT +
            "echo \"Normal Phone Mode restored: a2dp.sink=\$(getprop bluetooth.profile.a2dp.sink.enabled), a2dp.source=\$(getprop bluetooth.profile.a2dp.source.enabled), CoD=\$(getprop bluetooth.device.class_of_device)\""
    }

    fun buildEnableA2dpSinkCommand(): String {
        return RESETPROP_SETUP +
            "if [ -n \"\$RP\" ]; then " +
            "\$RP -n bluetooth.profile.a2dp.sink.enabled true; " +
            "\$RP -n bluetooth.profile.a2dp.source.enabled true; " +
            "\$RP -n bluetooth.profile.avrcp.controller.enabled true; " +
            "\$RP -n bluetooth.profile.avrcp.target.enabled true; " +
            "\$RP -n bluetooth.device.class_of_device 36,4,24; " +
            "else " +
            "setprop bluetooth.profile.a2dp.sink.enabled true; " +
            "setprop bluetooth.profile.avrcp.controller.enabled true; " +
            "setprop bluetooth.profile.avrcp.target.enabled true; " +
            "setprop bluetooth.device.class_of_device 36,4,24; " +
            "fi; " +
            RESTART_BT +
            "echo \"Dual Mode (experimental): a2dp.sink=\$(getprop bluetooth.profile.a2dp.sink.enabled), a2dp.source=\$(getprop bluetooth.profile.a2dp.source.enabled), CoD=\$(getprop bluetooth.device.class_of_device)\"; " +
            "echo 'If videos freeze with headphones connected, tap Normal Phone Mode.'"
    }

    fun buildEnableAuracastCommand(): String {
        return "setprop bluetooth.profile.bap.broadcast.source.enabled true && " +
            "setprop bluetooth.profile.bap.broadcast.assist.enabled true && " +
            "setprop bluetooth.profile.bap.unicast.client.enabled true && " +
            "echo 'LE Audio Broadcast properties updated. Toggle Bluetooth OFF/ON to reload stack.'"
    }

    fun buildDumpBluetoothPropsCommand(): String {
        return "getprop | grep -iE 'bluetooth\\.(profile\\.(a2dp|avrcp|bap|csip|hap)|device\\.class_of_device)' | sort; " +
            "echo '--- Active Profiles ---'; " +
            "dumpsys bluetooth_manager 2>/dev/null | grep -E '^Profile: |A2DP Sink State:|mA2dpOffloadEnabled:|ScanMode:|  Name:' | head -n 30 || true"
    }
}
