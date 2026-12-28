#!/system/bin/sh
# Runs when tapping the "Action" button in Magisk / KernelSU / APatch

echo "=== BtRelay Bluetooth Profile Check ==="
echo "Device: $(getprop ro.product.model) ($(getprop ro.product.device))"
echo "Android: $(getprop ro.build.version.release) (API $(getprop ro.build.version.sdk))"
echo ""
echo "[Active Bluetooth Properties]"
echo "class_of_device:      $(getprop bluetooth.device.class_of_device)"
echo "a2dp.sink:            $(getprop bluetooth.profile.a2dp.sink.enabled)"
echo "a2dp.source:          $(getprop bluetooth.profile.a2dp.source.enabled)"
echo "avrcp.controller:     $(getprop bluetooth.profile.avrcp.controller.enabled)"
echo "avrcp.target:         $(getprop bluetooth.profile.avrcp.target.enabled)"
echo "bap.broadcast.source: $(getprop bluetooth.profile.bap.broadcast.source.enabled)"
echo "bap.broadcast.assist: $(getprop bluetooth.profile.bap.broadcast.assist.enabled)"
echo "bap.unicast.client:   $(getprop bluetooth.profile.bap.unicast.client.enabled)"
echo ""
echo "[BtRelay Install Status]"
if pm path com.btrelay.app >/dev/null 2>&1; then
    pm path com.btrelay.app
    if dumpsys package com.btrelay.app | grep -qE "android\.permission\.BLUETOOTH_PRIVILEGED: granted=true"; then
        echo "BLUETOOTH_PRIVILEGED: GRANTED (priv-app)"
    else
        echo "BLUETOOTH_PRIVILEGED: NOT GRANTED (install BtRelay-Edge50Pro-Magisk-WithAPK.zip and remove any /data/app copy)"
    fi
else
    echo "com.btrelay.app is not installed yet."
fi
echo ""
echo "[Active Bluetooth Profiles]"
dumpsys bluetooth_manager 2>/dev/null | grep -E "^Profile: |A2DP Sink State:|mA2dpOffloadEnabled:|ScanMode:|  Name:" | head -n 30 || echo "(dumpsys unavailable)"
echo ""
echo "Log saved at /data/local/tmp/btrelay_magisk.log"
