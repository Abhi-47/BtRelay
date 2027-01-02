# BtRelay — Wireless Multi-Device & Virtual 5.1 / 7.1 Surround Audio Hub

**BtRelay** turns your Android phones, tablets, and Bluetooth speakers into a low-latency **wireless multi-device surround system** over Wi-Fi — with **no root or Magisk module required**.

## What's New in v1.3.5

- **Dynamic `REMOTE_SUBMIX` Release (Fixes Silent Projector Speakers):** `ShellCaptureMain` now opens `REMOTE_SUBMIX` **only when** a Host or Receiver is connected (`!paused && hasActiveTarget()`). When idle (or 8s after disconnect), it automatically releases audio back to the projector's built-in speakers (`STANDBY (Projector Speaker)`, honest `kbps=0`).
- **Audit Fixes:** Resets `adpcmState` when opening each capture session (eliminates reconnect pops), counts `bytesWindow` only when a UDP packet is sent, and generates a fresh `clientId` on every `WifiAudioReceiver.connect()` so delayed leave packets can never kick a new session off the Host.
- **Clean 48 kHz PCM Default (`v1.3.4`):** `ShellCaptureMain` defaults to uncompressed **48 kHz PCM** (never sending ADPCM to `directRx` or older phone apps), and `WifiAudioReceiver` also includes `AdpcmCodec` decoding.
- **Lower Latency & Steady Bitrate (`v1.3.2`–`v1.3.3`):** Aligned `340`-frame packets end-to-end (`1400 B` < `1500` MTU — eliminates 2× packet splitting), zero-allocation UDP input loop on Host, `WIFI_MODE_FULL_LOW_LATENCY` lock on Host, tighter buffers (`28 ms` capture, `16 KB` UDP sockets, `40 ms` Balanced / `24 ms` Ultra Low), and **1-second EMA-smoothed bitrate** (`rx` shown when `packetsOut == 0`).
- **Tip:** For lowest Wi-Fi jitter with zero added delay, run the projector and Host phone on **5 GHz** (e.g., `5180 MHz`, Wi-Fi 5).

## Previously in v1.3.0

- **Stereo + Sub (2.1) Mode:** Dedicated `2.1` mode (`FL`, `FR`, `120 Hz LFE`) alongside `2.0`, `5.1`, `7.1`, and `Subwoofer Only`.
- **Host Remote Control of Projector (`UDP :5008`):** The Host **Relay** tab automatically shows a **Projector Connected** control card allowing you to switch between **Stream to Host** and **Use Projector Speaker** (releases `REMOTE_SUBMIX`), **Mute / Unmute** the projector stream, and sync **bitrate / sample rate** (`48 / 32 / 24 / 16 kHz`) directly from the Host phone.
- **Always-On Projector Daemon (`ShellCaptureMain`):** Zero-root `uid=2000` (`com.android.shell`) `REMOTE_SUBMIX` capture daemon that waits for Wi-Fi on boot, remembers the last Host IP, and auto-reconnects across hotspot restarts. For **boot-safe auto-start** on `Hi3751V350` projectors, use `AkProjector-Launcher`'s `BOOT_COMPLETED` + localhost ADB (`127.0.0.1:5555`) launcher hook (do **not** use `/data/local/nlsu/update_after_boot.sh` or disable `com.newlink.nlprovision`).

See [PROJECT_MEMORY.md](PROJECT_MEMORY.md) for full hardware context, boot-safety rules, and protocol notes.

## Previously in v1.2.0

- **Stream Bitrate / Quality Selector (Fixes Clipping on Older Devices):** Choose `High (1536 kbps / 48 kHz)`, `Balanced (1024 kbps / 32 kHz)`, `Low (768 kbps / 24 kHz)`, or `Ultra Low (512 kbps / 16 kHz)` on the Host **Relay** tab. Mono speaker roles (`FL`, `FR`, `C`, `LFE`, `SL`, `SR`, `RL`, `RR`) now transmit as **1-channel PCM**, halving Wi-Fi bitrate again (`256–768 kbps`)!
- **Soft-Knee Anti-Clipping Limiter:** Smooth limiter in `AudioMath` and `SurroundSplitter` prevents harsh digital clipping/crackling on older DACs, bass-heavy tracks, or boosted gain.
- **Subwoofer Only Mode:** One-tap **Subwoofer Only** (`SUB`) mode isolates pure 120 Hz low-pass bass (LFE) across the Host and all receivers with a dedicated LFE meter.
- **Host Phone as a Receiver:** The **Host Plays** channel selector is always visible inside **Output Routing** so the Host phone itself can output any chosen channel (`All`, `FL`, `FR`, `C`, `LFE`, `SL`, `SR`, `RL`, `RR`, pairs) to its speaker or Bluetooth headset.
- **Hotspot Auto-Discovery Probe (`BTRP`):** Projector Sender now probes the Wi-Fi gateway (mobile hotspot host) and subnet broadcast on UDP `:5006`, and Host replies directly with `BTRD`, so auto-detection works even on isolated phone hotspots (`10.x.x.x`). Also fixed the duplicate `"LIVE: LIVE"` label.

## Previously in v1.1.0

- **Virtual 5.1 & 7.1 Host-Side Surround Splitter:** Your projector or PC sends full 48 kHz stereo audio over Wi-Fi once. The **Host** phone splits it in real time into **FL, FR, C (dialogue), LFE (120 Hz bass), SL, SR** (5.1) or **+ RL, RR** (7.1) using zero-allocation Mid/Side + Butterworth crossover + Haas delay DSP.
- **Per-Receiver Speaker Role Selection:** Every receiver phone picks the exact channel it wants (`All`, `FL`, `FR`, `C`, `LFE`, `SL`, `SR`, `RL`, `RR`, `FL+FR`, `SL+SR`, `RL+RR`) in the **Receiver** tab, with instant live switching and host-side override dropdowns in **Devices**.
- **Projector Sender Auto-Connects to Host:** `BtRelay-ProjectorSender.apk` now auto-discovers your **BtRelay Host** phone on Wi-Fi (`BTRD` on UDP `:5007`) and streams full stereo directly to `<HOST_IP>:5004` — no typing IPs with a TV remote! (Manual IP entry is still supported and remembered.)
- **Refreshed Surround UI:** Live 5.1 / 7.1 channel activity meters on the Host **Relay** tab, Host phone speaker role picker, Receiver active-channel badge & host-mode status, and per-client role selector menu in **Devices**.
- **Magisk Module Removed:** Because audio is bridged cleanly over Wi-Fi instead of spoofing the phone as a Classic Bluetooth A2DP Sink, the Magisk module and zip artifacts have been removed completely.

> **Honest audio note:** Because Wi-Fi / projector capture delivers 2.0 stereo PCM, the 5.1 / 7.1 output is **virtual upmixed surround** (frequency/phase/delay steered) rather than discrete movie-track stems.

## Included APKs (from GitHub Releases)

| APK | Install On | Purpose |
| :--- | :--- | :--- |
| **`BtRelay.apk`** | Host phone + every Receiver phone/tablet | Full app with **Relay** (Host), **Devices**, **Receiver**, and **System** tabs |
| **`BtRelay-ProjectorSender.apk`** | Android TV / smart projector (Android 10+) | Ultra-lightweight TV-remote-friendly sender that auto-streams full stereo to the Host (`:5004`) |

## Quick Setup: Projector → Host → 5.1 / 7.1 Phones

1. **Connect all devices to the same Wi-Fi network.**
2. **Host phone (`BtRelay.apk` → Relay tab):**
   - Select **Wi-Fi** input (`UDP :5004`).
   - Under **Surround Splitter**, choose **Virtual 5.1** or **Virtual 7.1**.
   - Optionally pick which channel the Host phone itself plays (e.g. **C** for center dialogue or **All**).
   - Tap **Start Relaying Audio**.
3. **Projector (`BtRelay-ProjectorSender.apk`):**
   - Open the app — it auto-discovers the Host on Wi-Fi and pushes full stereo audio straight to `<HOST_IP>:5004`.
   - Use **SEND TEST TONE (CHECK WIFI)** to verify Wi-Fi audio routing before capturing media.
4. **Receiver phones (`BtRelay.apk` → Receiver tab):**
   - Tap **Join** on your Host phone card.
   - Pick each phone's **Speaker Channel Role** (`FL`, `FR`, `C`, `LFE`, `SL`, `SR`, `RL`, `RR`, pairs, or `All`).
   - Each phone plays its chosen channel out to its speaker or paired Bluetooth headset simultaneously!

## App Tabs Overview

- **Relay (Host):** Live stereo VU meter, **Virtual 5.1 / 7.1 Surround Splitter** with live channel activity bars & Host output role, latency presets (`Ultra Low` / `Balanced` / `Stable`), input selector (`Wi-Fi`, `Phone`, `USB/Mic`, `BT Sink`, `Test`), and output switches (`Local BT`, `Wi-Fi Broadcast`, optional `LAN Multicast`).
- **Devices:** Connected Wi-Fi receivers with live transport (`unicast`/`multicast`), packet count, mute/kick buttons, and a **Role dropdown** to override any receiver's channel; plus Bluetooth scanner/badges.
- **Receiver:** **Speaker Channel Role** picker showing the Host's active surround mode and confirmed playing channel, auto-discovered Host list, and manual IP entry.
- **System:** Capability inspector, optional root BT diagnostic commands, and copyable `ffmpeg` / `tools/tv_sender.py` commands.

## Wire Protocol & Ports

| Port | Purpose |
| :--- | :--- |
| `5004/UDP` | Incoming TV/Projector/PC audio (`BTR1` framed or raw PCM16LE 48 kHz stereo) |
| `5005/UDP` | Outgoing audio to receivers (Unicast per-channel + optional Multicast `239.255.42.99`) |
| `5006/UDP` | Receiver join/keepalive (`BTRJ` incl. requested channel) & leave (`BTRL`) control |
| `5007/UDP` | Host & Projector discovery beacons (`BTRD` incl. active surround mode `2.0`/`5.1`/`7.1`) |

- **`BTR1` header byte 11 (`flags`):** bit `0` = muted, bit `1` = multicast, bits `2..5` = confirmed `ChannelRole` wire ID (`0..11`). Fully backward-compatible with older receivers.

## Stream from PC / Linux (Optional)

```bash
# Quick test with included Python helper
python tools/tv_sender.py --host <HOST_IP> --port 5004 --mode tone

# Stream Windows system audio with ffmpeg
ffmpeg -f dshow -i audio="Stereo Mix" -ar 48000 -ac 2 -f s16le udp://<HOST_IP>:5004
```

## Build

GitHub Actions automatically runs unit tests (`:app:testDebugUnitTest`), builds both `:app:assembleDebug` (`BtRelay.apk`) and `:sender:assembleDebug` (`BtRelay-ProjectorSender.apk`), and publishes them on every `v*` tag release.
