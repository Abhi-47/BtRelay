#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/local/tmp/btrelay_magisk.log

# Wait until boot completes before logging diagnostics
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 5

# Re-apply Headphones CoD via resetprop if vendor init overwrote system.prop during boot.
COD_BEFORE="$(getprop bluetooth.device.class_of_device)"
if [ "$COD_BEFORE" != "36,4,24" ]; then
    if command -v resetprop >/dev/null 2>&1; then
        resetprop -n bluetooth.device.class_of_device 36,4,24 2>/dev/null || true
    elif [ -x /data/adb/magisk/magisk ]; then
        /data/adb/magisk/magisk resetprop -n bluetooth.device.class_of_device 36,4,24 2>/dev/null || true
    elif [ -x /data/adb/ksu/bin/resetprop ]; then
        /data/adb/ksu/bin/resetprop -n bluetooth.device.class_of_device 36,4,24 2>/dev/null || true
    elif [ -x /data/adb/ap/bin/resetprop ]; then
        /data/adb/ap/bin/resetprop -n bluetooth.device.class_of_device 36,4,24 2>/dev/null || true
    fi
fi

{
    echo "=== BtRelay Edge 50 Pro Magisk Boot Check ==="
    date
    echo "Device: $(getprop ro.product.model) ($(getprop ro.product.device)) Android $(getprop ro.build.version.release)"
    echo "class_of_device (before): $COD_BEFORE"
    echo "class_of_device (active): $(getprop bluetooth.device.class_of_device)"
    echo "a2dp.sink: $(getprop bluetooth.profile.a2dp.sink.enabled)"
    echo "a2dp.source: $(getprop bluetooth.profile.a2dp.source.enabled)"
    echo "avrcp.controller: $(getprop bluetooth.profile.avrcp.controller.enabled)"
    echo "avrcp.target: $(getprop bluetooth.profile.avrcp.target.enabled)"
    echo "bap.broadcast.source: $(getprop bluetooth.profile.bap.broadcast.source.enabled)"
    echo "bap.broadcast.assist: $(getprop bluetooth.profile.bap.broadcast.assist.enabled)"
    echo "bap.unicast.client: $(getprop bluetooth.profile.bap.unicast.client.enabled)"
    if pm path com.btrelay.app >/dev/null 2>&1; then
        echo "BtRelay APK path: $(pm path com.btrelay.app)"
        echo "BLUETOOTH_PRIVILEGED:"
        dumpsys package com.btrelay.app | grep -m1 "android.permission.BLUETOOTH_PRIVILEGED" || echo "  (not declared/granted)"
    else
        echo "BtRelay APK: not installed yet"
    fi
} > "$LOG" 2>&1
