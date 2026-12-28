# Root & Custom ROM Configuration Guide

If you run **BtRelay** on a rooted phone or a custom AOSP build, you can unlock deeper Bluetooth profiles that stock Android hides from regular apps.

## 1. Enable A2DP Sink (Receive TV Bluetooth Audio on Phone)

### Temporary / Root Test (ADB or Termux/Magisk)
```bash
su -c "setprop bluetooth.profile.a2dp.sink.enabled true"
su -c "setprop bluetooth.profile.avrcp.controller.enabled true"
su -c "setprop bluetooth.profile.avrcp.target.enabled true"
su -c "setprop bluetooth.device.class_of_device 36,4,24"
```
Toggle Bluetooth **OFF → ON** so the Bluetooth stack reloads the enabled profile and Headphones Class of Device (`36,4,24` = `0x240418` makes TVs/projectors/phones show it as Headphones instead of a phone or car — forget & re-pair if already paired), then tap **Make Phone Visible to TV** in **BtRelay → Devices** and check **BtRelay → System** for `A2DP Sink Proxy: Bound`.

> **Note:** Many vendor/stock ROMs either ignore runtime `setprop` changes on boot or ship the Bluetooth HAL without `a2dp_sink` audio input routing wired into `audio_policy_configuration.xml`. Full TV-to-phone A2DP Sink routing works best on custom ROMs / Android Automotive builds where `a2dp_sink` is built into the audio policy.

### Persistent Custom ROM Overlay (`bluetooth.prop` / `vendor.prop`)
```ini
bluetooth.profile.a2dp.sink.enabled=true
bluetooth.profile.avrcp.controller.enabled=true
```

## 2. Enable LE Audio / Auracast Broadcast Source

On devices with LE Audio–capable Bluetooth chipsets:
```bash
su -c "setprop bluetooth.profile.bap.broadcast.source.enabled true"
su -c "setprop bluetooth.profile.bap.broadcast.assist.enabled true"
su -c "setprop bluetooth.profile.bap.unicast.client.enabled true"
```
Toggle Bluetooth **OFF → ON**, then open **BtRelay → Devices → Auracast / Share**.

## 3. Install as a Privileged System App (`BLUETOOTH_PRIVILEGED`)

To let BtRelay call hidden `BluetoothA2dp.connect()` / `BluetoothA2dpSink.connect()` APIs directly:

1. Place the signed APK at:
   `/system/priv-app/BtRelay/BtRelay.apk`
2. Place `docs/privapp-permissions-btrelay.xml` at:
   `/system/etc/permissions/privapp-permissions-btrelay.xml`
3. Reboot and confirm in **BtRelay → System** that `BLUETOOTH_PRIVILEGED` reads **Granted (priv-app)**.

## 4. Inspect Active Bluetooth Profile Flags

```bash
adb shell "getprop | grep -iE 'bluetooth\.profile\.(a2dp|avrcp|bap|csip|hap)'"
```
