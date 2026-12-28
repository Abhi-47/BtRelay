#!/system/bin/sh
MODDIR=${0%/*}
LOG=/data/local/tmp/btrelay_magisk.log

# Wait until boot completes before logging diagnostics
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 5

{
    echo "=== BtRelay Magisk Boot Check ==="
    date
    echo "Device: $(getprop ro.product.model) ($(getprop ro.product.device)) Android $(getprop ro.build.version.release)"
    echo "class_of_device: $(getprop bluetooth.device.class_of_device)"
    echo "a2dp.sink: $(getprop bluetooth.profile.a2dp.sink.enabled)"
    echo "a2dp.source: $(getprop bluetooth.profile.a2dp.source.enabled)"
    echo "avrcp.controller: $(getprop bluetooth.profile.avrcp.controller.enabled)"
    echo "avrcp.target: $(getprop bluetooth.profile.avrcp.target.enabled)"
    echo "bap.broadcast.source: $(getprop bluetooth.profile.bap.broadcast.source.enabled)"
    echo "bap.broadcast.assist: $(getprop bluetooth.profile.bap.broadcast.assist.enabled)"
    echo "bap.unicast.client: $(getprop bluetooth.profile.bap.unicast.client.enabled)"
    if pm path com.btrelay.app >/dev/null 2>&1; then
        echo "BtRelay APK path: $(pm path com.btrelay.app)"
        if dumpsys package com.btrelay.app | grep -qE "android\.permission\.BLUETOOTH_PRIVILEGED: granted=true"; then
            echo "BLUETOOTH_PRIVILEGED: GRANTED (priv-app)"
        else
            echo "BLUETOOTH_PRIVILEGED: NOT GRANTED (installed as normal app under /data/app; flash WithAPK zip to install as priv-app)"
        fi
    else
        echo "BtRelay APK: not installed yet"
    fi
} > "$LOG" 2>&1
