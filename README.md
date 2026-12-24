# WhisperLine

**WhisperLine** is a serverless, end-to-end encrypted (E2EE) 2-person peer-to-peer (P2P) voice calling app for Android, powered by a **native C++ (Android NDK) VoIP engine** for ultra-low latency and crystal-clear audio.

No accounts, no phone numbers, and no central signaling servers required — pair two phones once by scanning a QR code, and call directly over LAN, Wi-Fi, or mobile data with automatic NAT traversal and optional stateless relay fallback.

---

## Key Features

- **Relay-assisted direct P2P upgrade** — calls ring instantly (~100 ms) over the WebSocket relay, peers exchange encrypted candidates, and audio switches mid-call to direct UDP when NAT allows (otherwise stays on relay).
- **Native C++ VoIP Audio Engine (`libwhisperline_voice.so`)**
  - **Google Oboe** full-duplex low-latency audio I/O (`AAudio` on Android 8.1+ with `OpenSL ES` fallback), `SharingMode::Exclusive` (auto-fallback to `Shared`), `VoiceCommunication` usage & input preset, 48 kHz mono PCM16.
  - **Zero-GC, Lock-Free Audio Path**: Lock-free SPSC ring buffers decouple the real-time Oboe audio callbacks from worker threads — zero heap allocations, zero mutex locks, and zero JNI calls on the audio thread.
  - **Native `libopus` (v1.5.2)**: `OPUS_APPLICATION_VOIP`, 48 kHz mono, 10 ms frames (480 samples, 1:1 with RNNoise), in-band FEC, DTX, Packet Loss Concealment (PLC), and adaptive 16–32 kbps bitrate tuning.
  - **Native 48 kHz Voice DSP**: 80 Hz high-pass filter, NLMS acoustic echo canceler (AEC), **RNNoise** neural noise suppression (toggleable live in-call), and smooth AGC with soft-knee limiting.
  - **Non-Blocking `poll()` UDP Transport & Adaptive Jitter Buffer**: Dedicated high-priority native UDP thread adopting the NAT-punched socket FD, 12-byte RTP-style media header, 10–80 ms adaptive jitter buffer with burst trimming, lock-free futex worker wakeups, periodic NAT keepalives, and live RTT measurement.
- **End-to-End Encryption (E2EE)**
  - **Ed25519** long-term device identity keys and **X25519** ephemeral Diffie-Hellman per-call key exchange (forward secrecy).
  - **ChaCha20-Poly1305 AEAD** (RFC 8439) encryption for all control messages and voice frames (implemented in native C++ on the media hot path).
  - **Safety Number** fingerprint display for out-of-band verification and `EncryptedSharedPreferences` for local key and call log storage.
- **Serverless Discovery & NAT Traversal**
  - Local LAN UDP broadcast discovery, STUN endpoint discovery, UPnP IGD automatic port mapping, Mainline DHT (BEP-44) signed mutable endpoint publishing, UDP hole punching, and manual encrypted invite tokens (`WL-INV:...`).
  - **Optional Stateless Relay Fallback**: Seamless fallback to a self-hosted UDP (`relay/whisperline_relay.py`) or WebSocket (`relay/ws_relay.js`) relay for symmetric CGNAT networks without ever exposing plaintext or keys.
- **Android System & Call Reliability**
  - Automatic audio routing (`AudioManager.MODE_IN_COMMUNICATION`, `AUDIOFOCUS_GAIN`, wired headset & Bluetooth `BroadcastReceiver` + `AudioDeviceCallback`).
  - Background and screen-off persistence via Foreground Service (`specialUse|microphone|mediaPlayback`), `PARTIAL_WAKE_LOCK`, `WifiLock`, boot auto-start, and full-screen incoming call notifications.
  - Tappable **Live Diagnostics Overlay** on the call screen showing real-time `RTT (ms)`, `Jitter (ms)`, `Loss (%)`, `Bitrate (kbps)`, active codec, and audio route (`Headset / Bluetooth / Speaker / Earpiece`).

---

## Architecture Overview

```text
┌──────────────────────────────────────────────────────────────────────────┐
│                        Jetpack Compose UI (Kotlin)                       │
│         HomeScreen  •  QrPairScreen  •  CallScreen (+ Diagnostics)       │
└────────────────────────────────────┬─────────────────────────────────────┘
                                     │ StateFlow (CallServiceHolder)
┌────────────────────────────────────▼─────────────────────────────────────┐
│                   CallForegroundService (Kotlin / OS)                    │
│     Lifecycle • Notifications • WakeLock/WifiLock • AudioManager Route   │
├────────────────────────────────────┬─────────────────────────────────────┤
│  Signaling & Discovery (Kotlin)    │   NativeVoiceEngine.kt (JNI Bridge) │
│  • STUN / UPnP / Mainline DHT      │   • AudioFocus & Headset Routing    │
│  • LAN Broadcast & Hole Punching   │   • CallStats Telemetry             │
│  • X25519 + Ed25519 Handshake      │                                     │
│  • OkHttp WebSocket Relay (wss://) │                                     │
└──────────────────┬─────────────────┴──────────────────┬──────────────────┘
                   │ dup() NAT-punched UDP FD           │ JNI
┌──────────────────▼────────────────────────────────────▼──────────────────┐
│              Native C++17 VoIP Engine (app/src/main/cpp/)                │
│  Oboe Audio I/O ──▶ Lock-Free SPSC ──▶ DSP (HPF + AEC + RNNoise + AGC)  │
│        ▲                                             │                   │
│        │                                             ▼                   │
│  Lock-Free SPSC ◀── libopus Decode ◀── Adaptive Jitter Buffer (40-160ms) │
│                                                      ▲                   │
│  libopus Encode ──▶ ChaCha20-Poly1305 AEAD ──▶ Non-Blocking poll() UDP  │
└──────────────────────────────────────────────────────────────────────────┘
```

### Repository Structure

| Path | Description |
| :--- | :--- |
| `app/src/main/cpp/` | Native C++17 VoIP engine (`CMakeLists.txt`, Oboe I/O, lock-free SPSC ring buffer, DSP, libopus, adaptive jitter buffer, ChaCha20-Poly1305, `poll()` UDP transport, JNI bridge) |
| `app/src/main/cpp/third_party/` | Vendored `opus` (v1.5.2) and `rnnoise` (v0.1.1) C sources |
| `app/src/main/java/com/whisperline/app/audio/` | `NativeVoiceEngine.kt` (JNI bridge + `AudioManager` routing), `RingtonePlayer.kt` |
| `app/src/main/java/com/whisperline/app/network/` | `P2PCallTransport.kt`, `UdpSocketRouter.kt`, `StunClient.kt`, `UpnpPortMapper.kt`, `DhtClient.kt`, `Bencode.kt` |
| `app/src/main/java/com/whisperline/app/crypto/` | `IdentityManager.kt`, `CallCrypto.kt`, `PairingPayload.kt`, `CallLogManager.kt` |
| `app/src/main/java/com/whisperline/app/service/` | `CallForegroundService.kt`, `BootReceiver.kt`, `ServiceWatchdogReceiver.kt` |
| `app/src/main/java/com/whisperline/app/ui/` | `HomeScreen.kt`, `QrPairScreen.kt`, `CallScreen.kt`, Material 3 theme |
| `relay/` | Optional stateless UDP (`whisperline_relay.py`) and Node.js WebSocket (`ws_relay.js`) relay servers |
| `PROJECT_MAP.md` | Detailed architecture atlas and development log |

---

## Building from Source

### Prerequisites
- **JDK 21**
- **Android SDK** (`compileSdk 35`, `minSdk 26`, `targetSdk 35`)
- **Android NDK** `28.2.13676358`
- **CMake** `3.22.1` (installed via Android SDK Manager)

### Build Commands

```bash
# Debug APK (packages arm64-v8a & armeabi-v7a native libraries)
./gradlew assembleDebug

# Release APK
./gradlew assembleRelease
```

On Windows PowerShell / CMD:
```powershell
.\gradlew.bat assembleDebug
```

Built APKs are written to:
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release-unsigned.apk`

> **Note:** Check `gradle.properties` if `org.gradle.java.home` is set for a different OS, or override it on the command line with `-Dorg.gradle.java.home=/path/to/jdk-21`.

---

## Optional Relay Fallback

Direct P2P works automatically on LAN, UPnP-enabled routers, and cone NATs. For strict symmetric CGNAT networks (such as many mobile carriers), you can optionally run a zero-knowledge stateless relay server.

See [`relay/README.md`](relay/README.md) for deployment guides covering:
- **Stateless UDP Relay** (`relay/whisperline_relay.py`, Python 3, zero dependencies)
- **Stateless WebSocket Relay** (`relay/ws_relay.js`, Node.js, compatible with free HTTPS/WSS hosting)

---

## Testing Guide

1. **Pair Two Devices:** Install the APK on two Android devices (Android 8.0+), grant microphone/camera/notification permissions, and scan each other's QR code.
2. **Direct P2P & Live Diagnostics:** Start a call on Wi-Fi or mobile data and tap the telemetry pill on `CallScreen` to inspect live `RTT`, `Jitter`, `Loss %`, `Opus 48kHz • Low-Lat`, bitrate, and active audio route.
3. **Noise Suppression:** Toggle **NS On / NS Off** during a call in a noisy environment to compare RNNoise suppression live.
4. **Headset & Bluetooth Switching:** Plug/unplug wired earphones or connect/disconnect Bluetooth earbuds mid-call and verify audio seamlessly re-routes.
5. **Screen-Off Stability:** Lock the phone or switch apps during an active call to verify continuous audio via the foreground service notification.
