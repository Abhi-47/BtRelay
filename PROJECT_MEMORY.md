# BtRelay — Project Memory & Context

> **For future AI chats / contributors:** Read this file first when opening this repository to pick up with full verified architecture, hardware limits, and audio protocol details. **Keep `BtRelay` strictly separate from `GenProjector`.**

## 1. Repositories & Current Releases
- **BtRelay (this repo):** `https://github.com/Abhi-47/BtRelay` — Latest release: **`v1.3.4`** (`bf52467`).
  - `BtRelay.apk` (`com.btrelay.app`, `versionCode = 14`, `versionName = "1.3.4"`) — Host + Receiver hub.
  - `BtRelay-ProjectorSender.apk` (`com.btrelay.sender`, `versionCode = 14`, `versionName = "1.3.4"`) — Headless `uid=2000` `REMOTE_SUBMIX` projector daemon + TV UI.
  - Magisk module was **completely removed** in `v1.1.0`.
- **GenProjector (separate companion repo):** `https://github.com/Abhi-47/GenProjector` — Latest release: **`v1.1.3`** (`d56b903`). Handles projector launcher, manual focus chart, cursor overlay, Wi-Fi File Manager, and **safe `BOOT_COMPLETED` auto-start of `BtRelay`**.

## 2. Target Hardware & Network Profile
- **Projector:** `Hisilicon HiDPTAndroid Hi3751V350` (`EO9026`, `Newlink LT6XX`, Android 12 API 31, `armeabi-v7a`, `972 MB` RAM, `userdebug`, `SELinux Permissive`, `persist.adb.tcp.port=5555`).
  - **No `com.android.systemui`** → `MediaProjection` always returns `resultCode=0`.
  - **`audio.r_submix.default.so` IS present**, and `com.android.shell` (`uid=2000`) holds `CAPTURE_AUDIO_OUTPUT: granted=true` and is Doze-whitelisted.
  - **Solution:** `ShellCaptureMain.kt` runs via `app_process` with an explicit `com.android.shell` `AttributionSource` `ContextWrapper` (scrcpy pattern). Proven streaming VLC/system audio cleanly at **48 kHz PCM**.
- **Host phone:** `OnePlus CPH2807` (`OP6505L1`, Android 17 API 37).
- **Wi-Fi Link (verified 2026-12-30):** Connected to `AndroidAP` on **`5 GHz` (`5180 MHz`, Wi-Fi 5 / 802.11ac)**, `RSSI -45 dBm`, **180 Mbps Tx / 200 Mbps Rx**.
  - *Why 5 GHz matters:* On 2.4 GHz (`2412 MHz`), hotspot ping spiked `5.1–83.1 ms` (`21.8 ms` jitter). Switching to `5 GHz` eliminates most Wi-Fi contention/jitter with zero added audio delay.
- **Note on Phone Bluetooth A2DP Sink:** Ported OnePlus ROM crashes on A2DP Sink paths, and `boAt Rockerz 558 ANC` headphones cannot relay audio back to a phone — Wi-Fi streaming (`Projector → Host/Receivers`) is the reliable architecture.

## 3. Critical Boot-Safety Rule (NEVER VIOLATE)
> **DO NOT** use `/data/local/nlsu/update_after_boot.sh` (`busybox setsid`) or disable `com.newlink.nlprovision` on `Hi3751V350` projectors — doing so hung the projector indefinitely on the `loading` boot screen and forced a factory reset.

- **Safe auto-start method:** `GenProjector-Launcher` (`BOOT_COMPLETED` + `HomeActivity.onCreate()`) safely starts `ShellCaptureMain` via localhost ADB (`127.0.0.1:5555`) *after* Android finishes booting.
- **Manual ADB start command:**
  ```sh
  APK=$(pm path com.btrelay.sender | head -n1 | cut -d: -f2)
  CLASSPATH="$APK" nohup app_process /system/bin com.btrelay.sender.ShellCaptureMain >/data/local/tmp/btrelay_shell.log 2>&1 </dev/null &
  ```
- **Killing safely:** Never run `pkill -f ShellCaptureMain` inside `sh -c` (it kills itself with exit 143). Always match PID via `/data/local/tmp/btrelay_shell.pid` and `/proc/$P/cmdline`.

## 4. Wire Protocol & Ports
| Port | Purpose |
| :--- | :--- |
| `5004/UDP` | Projector/PC → Host incoming audio (`BTR1` header or raw PCM16LE stereo) |
| `5005/UDP` | Host/Projector → Receiver audio stream (Unicast per-channel + optional Multicast `239.255.42.99`) |
| `5006/UDP` | Receiver control: `BTRJ\|...` (join/keepalive + role), `BTRL\|...` (leave), `BTRP` (hotspot unicast discovery probe) |
| `5007/UDP` | Discovery beacon: `BTRD\|<name>\|<streamPort>\|<ctrlPort>\|<input>\|<surroundMode>` |
| `5008/UDP` | Host → Projector remote control: `BTPC\|PING/PAUSE/RESUME/MUTE/RATE/ADPCM` → `BTPS\|...` |

- **`BTR1` header (12 bytes):**
  - `0..3`: `"BTR1"` · `4..7`: uint32 seq · `8..9`: uint16 `sampleRate / 10` · `10`: channels (`1` or `2`)
  - `11` (`flags`): bit `0` = muted (`0x01`), bit `1` = multicast (`0x02`), bits `2..5` = `ChannelRole` wireId (`0x3C`), bit `6` = optional `IMA-ADPCM` (`0x40`).
- **Packet size:** Aligned end-to-end at **`340` stereo frames (`1360 B` PCM + `12 B` header + `28 B` IP/UDP = `1400 B` < `1500` MTU)** so packets are never split into 2 on the wire.

## 5. Key Version History & Lessons Learned
- **`v1.1.0`:** Host-side Virtual `5.1` / `7.1` DSP splitter (`SurroundSplitter.kt`), per-receiver `ChannelRole`, projector auto-host discovery, Magisk module removed.
- **`v1.2.0`:** Stream bitrate/quality selector (`1536k`/`1024k`/`768k`/`512k`), mono TX halving bitrate for mono roles, soft-knee anti-clipping limiter (`AudioMath.softLimit`), `Subwoofer Only` (`SUB`) mode, `Host Plays` role picker, hotspot `BTRP` unicast probe.
- **`v1.2.1–v1.2.4`:** Diagnosed absent `com.android.systemui`; built `ShellCaptureMain.kt` with `com.android.shell` `AttributionSource` `ContextWrapper` (verified live on Hi3751V350).
- **`v1.3.0–v1.3.1`:** Added `Stereo + Sub (2.1)` mode, Host remote control (`UDP :5008`), and `TvHomeActivity`.
- **`v1.3.2`:** Fixed bitrate display jitter (1s EMA smoothing instead of raw 150 ms deltas), showed `rx` count when `packetsOut == 0`, aligned `340`-frame packets (`256 → 340` eliminated 2× packet splitting), switched Host `runUdpInputLoop` to zero-allocation parsing, added Host `WIFI_MODE_FULL_LOW_LATENCY` lock, tightened buffers (`28 ms` capture, `16 KB` UDP sockets, `40 ms` Balanced / `24 ms` Ultra Low).
- **`v1.3.3`:** Added zero-lookahead 4:1 `AdpcmCodec.kt` (~`332 kbps`). **Bug found:** When a phone connected as `Companion Receiver` (`directRx=1`), `WifiAudioReceiver.kt` lacked the ADPCM decoder and played compressed nibbles as raw PCM static noise.
- **`v1.3.4` (Current):** Fixed permanently — `ShellCaptureMain` now **defaults to clean 48 kHz PCM** (`useAdpcm = false`, never sends ADPCM while `directReceivers` are attached), and `WifiAudioReceiver.kt` also includes `AdpcmCodec` decoding. All unit tests pass.

## 6. Build & CI Notes
- No local Gradle in Ubuntu chroot; GitHub Actions runs `:app:testDebugUnitTest`, `:app:assembleDebug`, and `:sender:assembleDebug` and publishes APK assets on every `v*` tag release.
- Each CI run generates a fresh debug keystore — uninstall the older APK first if `adb install -r` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.
