# BtRelay Magisk / KernelSU Module

Prepares `privapp-permissions-btrelay.xml` (and optional `priv-app` APK install) for `com.btrelay.app` **safely**, leaving Bluetooth profile flags at stock defaults on boot so normal Bluetooth headphone video playback never stalls under Qualcomm A2DP offload.

## Why Stock Defaults at Boot? (`v1.0.5`)
On Qualcomm/Oplus Android 14–17 devices with `A2dpOffloadEnabled=true`, forcing `bluetooth.profile.a2dp.sink.enabled=true` + `avrcp.controller.enabled=true` alongside `a2dp.source=true` (or forcing `bap.broadcast.*=true`) at boot can deadlock `btaudio_offload_aidl` (`CTRL_ACK_UNKNOWN` / `AudioFlinger` write timeouts), freezing video playback when normal headphones connect.

Instead, toggle modes on demand inside **BtRelay → System**:
- **TV Sink Mode (Receive BT from TV):** sets `a2dp.sink=true`, `avrcp.controller=true`, `a2dp.source=false`, `class_of_device=36,4,24` (Headphones), and restarts Bluetooth.
- **Normal Phone Mode (Restore Stock BT):** restores `a2dp.sink=false`, `avrcp.controller=false`, `bap.broadcast.*=false`, `a2dp.source=true`, `class_of_device=90,2,12`, and restarts Bluetooth.
- **Dual Mode (Experimental):** enables both `a2dp.sink=true` and `a2dp.source=true` (may freeze video playback on Qualcomm offload ROMs).

> **Note:** To grant `BLUETOOTH_PRIVILEGED`, flash `BtRelay-Edge50Pro-Magisk-WithAPK.zip` and uninstall any separate `/data/app` copy of `BtRelay.apk` so the `/system/priv-app/BtRelay/BtRelay.apk` install takes effect. Check **Magisk Action** to confirm `BLUETOOTH_PRIVILEGED: GRANTED (priv-app)`.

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
