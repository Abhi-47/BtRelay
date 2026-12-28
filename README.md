# BtRelay (Android TV Audio → Multi-Device Bluetooth Hub)

**BtRelay** is a Kotlin + Jetpack Compose Android app that turns your phone into a live audio hub capable of receiving TV audio and streaming it to **multiple Bluetooth headphones/speakers simultaneously** — designed to work on both **standard unrooted phones** and **rooted / custom ROM devices**.

## Honest Bluetooth Reality & How BtRelay Solves Both Halves

Stock Android restricts two parts of the classic "TV Bluetooth → Phone → Multiple Bluetooth headphones" pipeline:
1. **TV → Phone (`A2DP Sink`):** Disabled in most consumer ROMs and gated behind privileged APIs (`BLUETOOTH_PRIVILEGED`).
2. **Phone → Multiple Classic `A2DP` devices:** Stock third-party apps can stream to only **1** Classic Bluetooth output device at a time.

BtRelay handles this cleanly with **real working modes** for every device tier:

| Stage | Unrooted / Stock Phone | Rooted / Custom ROM / LE Audio |
| :--- | :--- | :--- |
| **TV → Phone Input** | **Wi-Fi UDP PCM** (port `5004`), **USB-C / Optical-to-USB / Aux Line-In**, or built-in **Test Tone** | Plus **Bluetooth A2DP Sink** (`bluetooth.profile.a2dp.sink.enabled=true` + `As TV Sink` button) |
| **Phone → Multiple Outputs** | **Local BT output** + **Wi-Fi Multi-Receiver Broadcast** (install BtRelay on extra phones/tablets — switch to **Receiver** tab; each feeds its own paired BT headphones!) | Plus native **Auracast / LE Audio Sharing** shortcut & **Samsung Dual Audio** shortcut |

## Tabs Overview

- **Relay:** Live stereo VU meter, pipeline diagram (`Source → Phone Hub → Outputs`), gain/mute controls, latency presets (`Ultra Low` / `Balanced` / `Stable`), input selector (`Wi-Fi`, `USB/Mic`, `BT Sink`, `Test`), and output switches (`Local BT`, `Wi-Fi Broadcast`, `LAN Multicast`).
- **Devices:** Bluetooth scanner & paired device list (with `LE Audio`, `TV/Display`, `Headset`, `A2DP` badges), `Auracast / Share` & `Dual Audio` shortcuts, plus connected Wi-Fi receiver clients with per-client mute/kick controls.
- **Receiver:** Turn any second Android phone into a wireless receiver node. Auto-discovers Host phones via UDP beacon on port `5007` (or connect by manual IP) and plays synchronized 48 kHz stereo PCM to its paired Bluetooth headphones.
- **System:** Live capability inspector (`Root`, `BLUETOOTH_PRIVILEGED`, `LE Audio`, `Auracast`, `A2DP Sink`, system properties, local Wi-Fi IP), confirmation-gated root commands to toggle AOSP Bluetooth profile props, and copyable TV/PC sender commands.

## Build & Run (Android Studio)

1. Open `C:\Users\Ak\.gemini\antigravity\scratch\BtRelay` in **Android Studio** (Meerkat / Narwhal or newer with JDK 17/21).
2. Let Gradle sync (configured for AGP `8.9.0`, Kotlin `2.1.0`, Compose BOM `2025.05.00`, Gradle `8.11.1`).
   - *Note:* `gradle/wrapper/gradle-wrapper.properties` is included; Android Studio will download/bootstrap Gradle automatically on first sync. If building from CLI, run `gradle wrapper` once to generate `gradlew` / `gradlew.bat` and `gradle-wrapper.jar`.
3. Run on a physical Android 8.0+ (`minSdk 26`, `targetSdk 35`) device.
4. Grant Bluetooth, Microphone (for USB/Line-In capture), and Notification permissions when prompted.

## Quick Test (No TV Needed Yet)

1. Install **BtRelay** on **Phone A** (Host) and **Phone B** (Receiver) on the same Wi-Fi network.
2. Pair Bluetooth headphones to **Phone A** and another pair to **Phone B**.
3. On **Phone A → Relay**: select **Test** input and tap **Start Relaying Audio**.
4. On **Phone B → Receiver**: tap **Join** on Phone A's discovered host card.
5. Both Bluetooth headsets play the stereo chime simultaneously!

## Stream Real TV / PC Audio over Wi-Fi

Send 48 kHz 16-bit little-endian stereo PCM to `<PHONE_IP>:5004`:

```bash
# Quick test with included Python helper (generates a stereo chime or reads stdin PCM)
python tools/tv_sender.py --host 192.168.1.42 --port 5004 --mode tone

# Stream Windows system audio with ffmpeg
ffmpeg -f dshow -i audio="Stereo Mix" -ar 48000 -ac 2 -f s16le udp://192.168.1.42:5004

# Pipe ffmpeg into tools/tv_sender.py for framed BTR1 packets with sequence numbers
ffmpeg -i http://tv-stream -ar 48000 -ac 2 -f s16le - | python tools/tv_sender.py --host 192.168.1.42 --port 5004 --mode stdin
```

## Wire Protocol & Ports

| Port | Purpose |
| :--- | :--- |
| `5004/UDP` | Incoming TV/PC audio (`BTR1` framed or raw PCM16LE 48 kHz stereo) |
| `5005/UDP` | Outgoing audio broadcast to receivers (unicast + optional multicast `239.255.42.99`) |
| `5006/UDP` | Receiver join/keepalive (`BTRJ`) & leave (`BTRL`) control channel |
| `5007/UDP` | Host LAN discovery beacons (`BTRD`) |

## Root & Custom ROM Setup

See [docs/ROOT_AND_CUSTOM_ROM.md](docs/ROOT_AND_CUSTOM_ROM.md) for AOSP `bluetooth.prop` flags and privileged installation (`privapp-permissions-btrelay.xml`).
