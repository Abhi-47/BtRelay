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

    fun buildEnableA2dpSinkCommand(): String {
        return "if command -v resetprop >/dev/null 2>&1; then RP=resetprop; " +
            "elif [ -x /data/adb/magisk/magisk ]; then RP='/data/adb/magisk/magisk resetprop'; " +
            "elif [ -x /data/adb/ksu/bin/resetprop ]; then RP=/data/adb/ksu/bin/resetprop; " +
            "elif [ -x /data/adb/ap/bin/resetprop ]; then RP=/data/adb/ap/bin/resetprop; " +
            "else RP=''; fi; " +
            "setprop bluetooth.profile.a2dp.sink.enabled true; " +
            "setprop bluetooth.profile.avrcp.controller.enabled true; " +
            "setprop bluetooth.profile.avrcp.target.enabled true; " +
            "if [ -n \"\$RP\" ]; then \$RP -n bluetooth.device.class_of_device 36,4,24; else setprop bluetooth.device.class_of_device 36,4,24; fi; " +
            "echo \"Active class_of_device: \$(getprop bluetooth.device.class_of_device)\"; " +
            "echo \"Active a2dp.sink: \$(getprop bluetooth.profile.a2dp.sink.enabled)\"; " +
            "echo 'Toggle Bluetooth OFF/ON (or reboot), then forget & re-pair on the TV/other device to refresh the Headphones icon.'"
    }

    fun buildEnableAuracastCommand(): String {
        return "setprop bluetooth.profile.bap.broadcast.source.enabled true && " +
            "setprop bluetooth.profile.bap.broadcast.assist.enabled true && " +
            "setprop bluetooth.profile.bap.unicast.client.enabled true && " +
            "echo 'LE Audio Broadcast properties updated. Toggle Bluetooth OFF/ON to reload stack.'"
    }

    fun buildDumpBluetoothPropsCommand(): String {
        return "getprop | grep -iE 'bluetooth\\.(profile\\.(a2dp|avrcp|bap|csip|hap)|device\\.class_of_device)' | sort; " +
            "echo '--- Bluetooth Manager ---'; " +
            "dumpsys bluetooth_manager 2>/dev/null | grep -iE 'enabled:|name:|class|scanmode|a2dpsink|0000110b|leaudio|broadcast' | head -n 30 || true"
    }
}
