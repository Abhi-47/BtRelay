#!/system/bin/sh
# Runs when tapping the "Action" button in Magisk / KernelSU / APatch

echo "=== BtRelay Bluetooth Profile Check ==="
echo "Device: $(getprop ro.product.model) ($(getprop ro.product.device))"
echo "Android: $(getprop ro.build.version.release) (API $(getprop ro.build.version.sdk))"
echo ""
echo "[Active Bluetooth Properties]"
COD_NOW="$(getprop bluetooth.device.class_of_device)"
echo "class_of_device:      $COD_NOW"
if [ "$COD_NOW" != "36,4,24" ]; then
    echo "  WARNING: expected 36,4,24 (Headphones). Vendor init may have overridden it — reboot or run resetprop -n bluetooth.device.class_of_device 36,4,24 then toggle BT OFF/ON."
fi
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
    dumpsys package com.btrelay.app | grep -m1 "BLUETOOTH_PRIVILEGED" || echo "BLUETOOTH_PRIVILEGED: not granted (flash with bundled APK to install as priv-app)"
else
    echo "com.btrelay.app is not installed yet."
fi
echo ""
echo "[All matching bluetooth.* props]"
getprop | grep -iE 'bluetooth\.(profile\.(a2dp|avrcp|bap)|device\.class_of_device)' | sort
echo ""
echo "[Running Bluetooth stack check]"
dumpsys bluetooth_manager 2>/dev/null | grep -iE 'A2dpSink|0000110b|LeAudio|Broadcast|enabled:|name:|scanmode|class' | head -n 30 || echo "(dumpsys unavailable)"
echo ""
echo "Log saved at /data/local/tmp/btrelay_magisk.log"
