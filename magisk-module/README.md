# BtRelay Magisk / KernelSU Module — Motorola Edge 50 Pro

Enables the AOSP Bluetooth profile flags needed for **E GATE Atom 4X → Rooted Motorola Edge 50 Pro → Multiple Bluetooth devices** and prepares privileged permission XML for `com.btrelay.app`.

## What It Enables (`system.prop`)
- `bluetooth.device.class_of_device=36,4,24` — advertises as Audio/Video Headphones (`0x240418`) so TVs/projectors/phones display it as Headphones instead of a phone or car
- `bluetooth.profile.a2dp.sink.enabled=true` — receive stereo Bluetooth audio from the Atom 4X projector
- `bluetooth.profile.avrcp.controller.enabled=true` — AVRCP media control from the sink side
- `bluetooth.profile.avrcp.target.enabled=true` — keeps AVRCP target control active
- `bluetooth.profile.bap.broadcast.source.enabled=true` — LE Audio / **Auracast** broadcast source (supported by Snapdragon 7 Gen 3)
- `bluetooth.profile.bap.broadcast.assist.enabled=true` — Auracast Broadcast Assistant (BASS)
- `bluetooth.profile.bap.unicast.client.enabled=true` — LE Audio unicast client
- `system/etc/permissions/privapp-permissions-btrelay.xml` — allowlists `BLUETOOTH_PRIVILEGED` when `BtRelay.apk` is installed as a priv-app

## Flash Options

### Option A: Props Only (Fastest — Test First!)
1. Flash `dist/BtRelay-Edge50Pro-Magisk.zip` directly in **Magisk / KernelSU / APatch**.
2. Reboot the Edge 50 Pro.
3. Open Magisk/KernelSU and tap **Action** on the module (or inspect `/data/local/tmp/btrelay_magisk.log`) to confirm all 5 properties read `true`.
4. Install `BtRelay.apk` normally, open **BtRelay → System**, and check:
   - `A2DP Sink Proxy: Bound`
   - `Auracast Broadcast Source: Supported`
   - `Audio Sharing Settings: Present`

### Option B: With `BtRelay` as Privileged System App (`BLUETOOTH_PRIVILEGED`)
Needed only if you want BtRelay to call hidden `BluetoothA2dp.connect()` / `BluetoothA2dpSink.connect()` directly from inside the app:
1. Build `BtRelay.apk` in Android Studio (*Build → Build APK(s)*).
2. Copy the APK into the zip at:
   `system/priv-app/BtRelay/BtRelay.apk`
3. Re-flash the zip and reboot.
4. Check **BtRelay → System** → `BLUETOOTH_PRIVILEGED: Granted (priv-app)`.

## Pairing With E GATE Atom 4X
1. On Edge 50 Pro: make sure Bluetooth is **ON**, then tap **Make Phone Visible to TV (5 min)** inside **BtRelay → Devices** (or keep *Settings → Connected devices → Pair new device* open).
2. Confirm in **Magisk Action** (or **BtRelay → System**) that `class_of_device` is `36,4,24` and `A2DP Sink Proxy` is `Bound`.
3. If the phone was paired previously, **Unpair / Forget** it on the TV/projector/other phone first so the cached icon clears, then pair again.
3. On E GATE Atom 4X: open *Settings → Remotes & Accessories / Bluetooth* → pair with **Motorola Edge 50 Pro**.
4. If the phone still does not appear on the projector after toggling BT OFF/ON, check `Action` output for `0000110b` / `A2dpSink` — some stock ROMs ignore simultaneous A2DP Source + Sink unless `bluetooth.profile.a2dp.source.enabled=false` is tested temporarily.
5. If the Atom 4X connects as **Media Audio** into the phone:
   - Use **Auracast / Share** (for multiple LE Audio earbuds) and/or **Wi-Fi Multi-Receiver** (for extra phones with classic Bluetooth headphones).

> **Safety / Rollback:** This module only sets `system.prop` flags, adds one permission XML, and writes a boot diagnostic log — zero vendor/framework binaries modified. To undo completely, disable/remove the module in Magisk/KernelSU and reboot.
