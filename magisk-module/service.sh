#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/local/tmp/btrelay_magisk.log

# Wait until boot completes before logging diagnostics
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 5

{
    echo "=== BtRelay Edge 50 Pro Magisk Boot Check ==="
    date
    echo "Device: $(getprop ro.product.model) ($(getprop ro.product.device)) Android $(getprop ro.build.version.release)"
    echo "a2dp.sink: $(getprop bluetooth.profile.a2dp.sink.enabled)"
    echo "avrcp.controller: $(getprop bluetooth.profile.avrcp.controller.enabled)"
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
