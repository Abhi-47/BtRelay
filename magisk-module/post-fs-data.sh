#!/system/bin/sh
# Runs early in post-fs-data (before zygote & com.android.bluetooth start) so readonly
# Bluetooth properties are overridden reliably even if vendor/product props set Phone CoD.

MODDIR=${0%/*}

if command -v resetprop >/dev/null 2>&1; then
    RP=resetprop
elif [ -x /data/adb/magisk/magisk ]; then
    RP="/data/adb/magisk/magisk resetprop"
elif [ -x /data/adb/ksu/bin/resetprop ]; then
    RP=/data/adb/ksu/bin/resetprop
elif [ -x /data/adb/ap/bin/resetprop ]; then
    RP=/data/adb/ap/bin/resetprop
else
    RP=resetprop
fi

# Headphones Class of Device (0x240418 = Service 0x24 Rendering+Audio, Major 0x04 A/V, Minor 0x18 Headphones)
$RP -n bluetooth.device.class_of_device 36,4,24 2>/dev/null || true
$RP -n bluetooth.profile.a2dp.sink.enabled true 2>/dev/null || true
$RP -n bluetooth.profile.avrcp.controller.enabled true 2>/dev/null || true
$RP -n bluetooth.profile.avrcp.target.enabled true 2>/dev/null || true
$RP -n bluetooth.profile.bap.broadcast.source.enabled true 2>/dev/null || true
$RP -n bluetooth.profile.bap.broadcast.assist.enabled true 2>/dev/null || true
$RP -n bluetooth.profile.bap.unicast.client.enabled true 2>/dev/null || true
