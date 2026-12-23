# SyncLoud

Sync audio across multiple Android phones over Wi-Fi or a portable hotspot—and play louder together with zero internet required.

## Download

**[Download SyncLoud-v1.0.1.apk (6.3 MB)](https://raw.githubusercontent.com/aniket1010/SyncLoud/main/releases/SyncLoud-v1.0.1.apk)**

- Supports **Android 5.0+** through **Android 15**.
- Tap the downloaded file on your phone and allow **Install unknown apps** if prompted.

## Features

- **Tight multi-phone sync**
  - NTP-style monotonic clock offset estimation with lowest-RTT filtering over `TCP_NODELAY` WebSockets.
  - Scheduled future playback starts (`+1100 ms`) with continuous drift correction (`PlaybackParams` micro-speed lock on Android 6.0+).
  - **Sync Pulse Test** (1-second click + visual flash) and **±250 ms Fine-Tune** delay nudge controls (`-10 / -1 / 0 / +1 / +10 ms`).
- **Loudness Boost Engine**
  - Android `LoudnessEnhancer` (API 19+) + `DynamicsProcessing` limiter (API 28+) with graceful fallback.
  - In-place DSP soft-knee limiter, **140 Hz Speaker Protect** high-pass filter, and 3 modes (`Party Punch`, `Loud & Clear`, `Flat Boost`).
  - Built-in 124 BPM stereo WAV demo beat generator for instant testing.
- **Native APK + Zero-Install Chrome Join**
  - The Host phone serves an offline-ready mobile join UI over HTTP/1.1 + WebSocket (port `8080`, HTTP `206` byte-range streaming) with an offline QR code.
  - Friends can install the APK (auto-discovered via UDP port `47890`) **or** scan the QR code and join right in Chrome.

## Quick Start

1. Connect all Android phones to the same Wi-Fi network, or turn on the Host phone's Portable Hotspot.
2. On the Host phone: open **SyncLoud** → **HOST A PARTY** → pick an audio file (`MP3`, `WAV`, `M4A`, `OGG`, `FLAC`) or use the built-in **Demo Beat** → tap **Max Vol**.
3. On friends' phones:
   - **No install:** Scan the Host's QR code → open in Chrome → **TAP TO SYNC & PLAY** → turn phone volume up.
   - **With APK:** Open **SyncLoud** → **JOIN AS SPEAKER** → tap the auto-discovered room (or type the IP shown under the QR code).
4. Tap **Sync Pulse**, align any phone that echoes using **Sync Fine-Tune**, then tap **PLAY ALL**.

## Build from Source

```bash
gradle testDebugUnitTest assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
