<p align="center">
  <img src="assets/ridecom-logo.png" width="140" alt="RideCom Logo" />
</p>

# RideCom v1.2.3 — Offline Motorcycle Helmet Intercom

Ultra-low-latency, 100% offline, full-duplex intercom between **Android**, **iPhone**, and **Windows PC** over local Wi-Fi Hotspot — built for Bluetooth helmet headsets without built-in intercom, with true lock-screen background operation and **zero Apple Developer fees**.

## Features (v1.2.3)
- **Motorcycle Wind-Killer DSP + Adaptive Wind VOX:** 4th-order Butterworth HPF (`240 Hz` Cruise / `310 Hz` Highway) + 256-pt STFT Wiener spectral wind suppressor with guaranteed speech-preserving gain floor and adaptive SNR VOX on both **Android** (native C++) and **iOS** (native Swift).
- **Native C `libopus` (v1.5.2) + Hardware-Clock Audio:** ~0.2–0.4 ms/frame on Android (zero JIT warmup stutter), `AVAudioEngine` (`VoiceProcessingIO` + `AVAudioSourceNode` + In-Band FEC & PLC) on iOS, and pull-driven `JitterWaveProvider` on Windows PC.
- **Talkspurt-Aware Adaptive Jitter Buffer:** Explicit `FLAG_TALKSPURT_END` signaling and deferred loss accounting eliminate false packet-loss spikes, trailing PLC buzz, and adaptive buffer inflation during speech pauses.
- **100% Offline Instant Auto-Heal:** Stateless Unicast UDP (`:50000`) + Bonjour/mDNS auto-discovery (with Android `MulticastLock`) + 1-Tap Hotspot Host & 1-Tap Reconnect to Last Rider.
- **Share App Audio (Android) & RideDJ (iOS) with Auto Voice Ducking:** Stream YouTube / music apps from Android (`AudioPlaybackCapture`) or local MP3/M4A files on iOS — music smoothly ducks to 15% whenever either rider speaks.
- **In-Helmet Audio Cues & Glove-Friendly OLED Cockpit UI:** Soft synthesized chimes on connect, disconnect, and mute, giant animated Mic/PTT button, live RTT/Loss/Buffer telemetry, and real-time Wind Filter & VOX tuning.

## Automated Free Builds (GitHub Actions)
Every push to `main` runs unit tests and builds:
1. **`RideCom-Android-APK`** (`app-debug.apk` with Native C `libopus` & `MotorcycleWindDsp` for `arm64-v8a` & `armeabi-v7a`)
2. **`RideCom-iOS-Unsigned-IPA`** (`RideCom-unsigned.ipa` ready for SideStore / Sideloadly)
3. **`RideCom-Windows-PC`** (Standalone single-file `RideComPC.exe`)

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full technical design and RideCom Protocol v1 specification.
