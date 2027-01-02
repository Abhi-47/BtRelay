# BtRelay — Complete Project Memory & Context

> **For future AI chats / contributors:** Read this file first when opening this repository to pick up with full verified architecture, hardware limits, audio protocol details, and audit fixes. **Keep all 3 repositories (`BtRelay`, `AkProjector`, `AkCast`) strictly separate — never merge.**

*Last updated: 2027-01-02*

---

## 1. All Repositories (Strictly Separate, under `Abhi-47`)

| Repo | Renamed From | Latest Release | Commit | Packages / APKs |
| :--- | :--- | :--- | :--- | :--- |
| **[`Abhi-47/BtRelay`](https://github.com/Abhi-47/BtRelay)** *(this repo)* | — | **[`v1.3.5`](https://github.com/Abhi-47/BtRelay/releases/tag/v1.3.5)** | `52d686d` | `com.btrelay.app` (`BtRelay.apk`, `versionCode=15`) · `com.btrelay.sender` (`BtRelay-ProjectorSender.apk`, `versionCode=15`) |
| **[`Abhi-47/AkProjector`](https://github.com/Abhi-47/AkProjector)** | `GenProjector` (2026-12-31) | **[`v2.1.2`](https://github.com/Abhi-47/AkProjector/releases/tag/v2.1.2)** | `d16be76` | `com.akprojector.launcher` (`AkProjector-Launcher.apk`) · `com.akprojector.remote` (`AkProjector-Remote.apk`) |
| **[`Abhi-47/AkCast`](https://github.com/Abhi-47/AkCast)** | `GenCast` (2026-12-31) | **[`v2.0.1`](https://github.com/Abhi-47/AkCast/releases/tag/v2.0.1)** | `1cd12c2` | `com.akcast.sender` (`AkCast-Sender.apk`) · `com.akcast.receiver` (`AkCast-Receiver.apk`) |

- Magisk module was **completely removed** in `v1.1.0`.

---

## 2. Target Hardware & Network Profile
- **Projector:** `Hisilicon HiDPTAndroid Hi3751V350` (`EO9026`, `Newlink LT6XX`, Android 12 API 31, `armeabi-v7a`, `972 MB` RAM, `userdebug`, `SELinux Permissive`, `persist.adb.tcp.port=5555`).
  - **No `com.android.systemui`** → `MediaProjection` always returns `resultCode=0`.
  - **`audio.r_submix.default.so` IS present**, and `com.android.shell` (`uid=2000`) holds `CAPTURE_AUDIO_OUTPUT: granted=true` and is Doze-whitelisted.
  - **Solution:** `ShellCaptureMain.kt` runs via `app_process` with an explicit `com.android.shell` `AttributionSource` `ContextWrapper` (scrcpy pattern). Proven streaming VLC/system audio cleanly at **48 kHz PCM**.
- **Host phone:** `OnePlus CPH2807` (`OP6505L1`, Android 17 API 37).
- **Wi-Fi Link (verified 2026-12-31):** Connected to `AndroidAP` on **`5 GHz` (`5180 MHz`, Wi-Fi 5 / 802.11ac)**, `RSSI -38 to -45 dBm`, **180 Mbps Tx / 200 Mbps Rx**.
  - Rotating hotspot IP history: `10.167.135.145` → `10.192.160.145` → **`172.22.185.145`**.
  - *Why 5 GHz matters:* On 2.4 GHz (`2412 MHz`), hotspot ping spiked `5.1–83.1 ms` (`21.8 ms` jitter). Switching to `5 GHz` eliminates most Wi-Fi contention/jitter with zero added audio delay.
- **Note on Phone Bluetooth A2DP Sink:** Ported OnePlus ROM crashes on A2DP Sink paths, and `boAt Rockerz 558 ANC` headphones cannot relay audio back to a phone — Wi-Fi streaming (`Projector → Host/Receivers`) is the reliable architecture.

---

## 3. Critical Boot-Safety & Speaker-Safety Rules

> **DO NOT** use `/data/local/nlsu/update_after_boot.sh` (`busybox setsid`) or disable `com.newlink.nlprovision` / `com.newlink.overseaslauncher` on `Hi3751V350` projectors — doing so hung the projector indefinitely on the `loading` boot screen and forced a factory reset.

- **Safe auto-start method:** `AkProjector-Launcher` (`BOOT_COMPLETED` + `HomeActivity.onCreate()`) safely starts `ShellCaptureMain` via localhost ADB (`127.0.0.1:5555`) *after* Android finishes booting.
- **Speaker-safety (`v1.3.5` CRITICAL FIX):** Prior to `v1.3.5`, `ShellCaptureMain` held `REMOTE_SUBMIX` open continuously even when `host=searching | directRx=0`, which routed all projector sound away from the built-in speakers (`Devices: remote_submix`).
  - Starting in **`v1.3.5`**, `ShellCaptureMain` opens `REMOTE_SUBMIX` **only when** `!paused && (manualHost != null || autoHost != null || directReceivers.isNotEmpty())`. When idle (or 8s after disconnect), it releases `REMOTE_SUBMIX` and reports **`STANDBY (Projector Speaker)`** (`kbps=0`), so built-in projector speakers work automatically!
- **Manual ADB start command:**
  ```sh
  APK=$(pm path com.btrelay.sender | head -n1 | cut -d: -f2)
  CLASSPATH="$APK" nohup app_process /system/bin com.btrelay.sender.ShellCaptureMain >/data/local/tmp/btrelay_shell.log 2>&1 </dev/null &
  ```
- **Killing safely:** Never run `pkill -f ShellCaptureMain` inside `sh -c` (it kills itself with exit 143). Always match PID via `/data/local/tmp/btrelay_shell.pid` and `/proc/$P/cmdline`.

---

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

---

## 5. Complete Version & Audit History
- **`v1.1.0`:** Host-side Virtual `5.1` / `7.1` DSP splitter (`SurroundSplitter.kt`), per-receiver `ChannelRole`, projector auto-host discovery, Magisk module removed.
- **`v1.2.0`:** Stream bitrate/quality selector (`1536k`/`1024k`/`768k`/`512k`), mono TX halving bitrate for mono roles, soft-knee anti-clipping limiter (`AudioMath.softLimit`), `Subwoofer Only` (`SUB`) mode, `Host Plays` role picker, hotspot `BTRP` unicast probe.
- **`v1.2.1–v1.2.4`:** Diagnosed absent `com.android.systemui`; built `ShellCaptureMain.kt` with `com.android.shell` `AttributionSource` `ContextWrapper` (verified live on Hi3751V350).
- **`v1.3.0–v1.3.1`:** Added `Stereo + Sub (2.1)` mode, Host remote control (`UDP :5008`), and `TvHomeActivity`.
- **`v1.3.2` (`311fd89`):** Fixed bitrate display jitter (1s EMA smoothing), showed `rx` count when `packetsOut == 0`, aligned `340`-frame packets (`256 → 340`), zero-alloc `runUdpInputLoop`, Host `WIFI_MODE_FULL_LOW_LATENCY`, tightened buffers (`28 ms` capture, `16 KB` UDP, `40 ms` Balanced / `24 ms` Ultra Low).
- **`v1.3.3` (`e0aa3f6`):** Added zero-lookahead 4:1 `AdpcmCodec.kt`. Exposed bug where `WifiAudioReceiver.kt` lacked ADPCM decoding → static noise in Companion Receiver mode.
- **`v1.3.4` (`bf52467`):** Reverted `ShellCaptureMain` default to clean **48 kHz PCM** (`useAdpcm = false`, never sends ADPCM while `directReceivers` are attached), AND added `AdpcmCodec` decoding to `WifiAudioReceiver.kt`.
- **`v1.3.5` (`52d686d`, Current):** Full audit fixes:
  - Dynamic `REMOTE_SUBMIX` capture/release (`STANDBY (Projector Speaker)` when idle → fixes silent projector speakers permanently!).
  - Resets `adpcmState` when opening each capture session (eliminates reconnect pop).
  - Counts `bytesWindow` only when a packet is actually sent (reports honest `kbps=0` in standby).
  - Fresh `clientId` on every `WifiAudioReceiver.connect()` so delayed `BTRL` leave packets from old sessions cannot kick a new session off the Host.

---

## 6. Pending & Build Notes
- **Installed on projector (2026-12-31):** `com.btrelay.sender` `v1.3.4` (manually stopped so speaker works) — **pending update to `v1.3.5`** once projector reconnects, then verify `dumpsys audio | grep -A 8 STREAM_MUSIC:` shows `Devices: speaker` while `BtRelay` is in `STANDBY (Projector Speaker)`.
- **No local Gradle in Ubuntu chroot:** GitHub Actions runs `:app:testDebugUnitTest`, `:app:assembleDebug`, and `:sender:assembleDebug` and publishes APK assets on every `v*` tag release.
- **Fresh CI debug keystores:** Uninstall the older APK first if `adb install -r` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.
