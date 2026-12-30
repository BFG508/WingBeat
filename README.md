![WingBeat](.github/assets/social-preview.png)

WingBeat shares playback audio between two Android phones over local Wi-Fi or a private hotspot, with no internet or mobile data. Each phone keeps its own pair of Bluetooth headphones and its own volume control. It is built for flights in Airplane Mode, trains, or any place where two people want to watch or listen together.

| Property | Detail |
| --- | --- |
| Platform | Android 8.0 to 15 (`minSdk 26` receiver, Android 10+ sender, `targetSdk 35`, `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) |
| Native core | Safe Rust workspace (`#![forbid(unsafe_code)]` in `wingbeat-core`, zero `unsafe` blocks in `wingbeat-jni`) |
| Android shell | Kotlin 2.0.21, Gradle Kotlin DSL, zero AndroidX, zero C++, zero CMake, zero BouncyCastle |
| Audio transport | 48 kHz stereo 16-bit PCM, 5 ms packets (960 B, 200 packets per second), UDP DSCP EF (`0xB8`) |
| Synchronization | Adaptive jitter buffer (5 ms to 45 ms), `dt`-normalized PI controller, Catmull-Rom resampling |
| Cryptography | NIST FIPS 203 `ML-KEM-768`, `PBKDF2-HMAC-SHA256` (120,000 iterations), `ChaCha20-Poly1305` AEAD |
| Local storage | `AndroidKeyStore` AES-256-GCM for saved PINs |
| License | GNU GPLv3 (`GPL-3.0-only`) |

## How it works

1. On phone A (sender), tap the center Bluetooth button and choose your primary headphones.
2. Tap the right button to start sharing. WingBeat starts a private local-only hotspot without mobile data and displays a `WB2|` QR code.
3. On phone B (receiver), tap the right button and scan the QR code. Both phones run the post-quantum `WBM2` mutual handshake over local Wi-Fi and start streaming encrypted audio.
4. Adjust each headset volume with its vertical bar, or tune the delay in 5 ms steps (long-press for 25 ms steps). WingBeat saves the calibrated delay separately for each Bluetooth headset name.

After the first pairing, **Reconectar** finds the sender on the same local network without scanning again.

> **DRM note:** Android `AudioPlaybackCapture` blocks apps that opt out of audio capture. Players such as Spotify, VLC, and YouTube work normally. Streaming services with strict DRM (for example Netflix or Movistar+) may output silence.

## Audio synchronization

Most audible drift between two phones comes from two sources: different Bluetooth codec latency across headsets (SBC, AAC, aptX, LDAC) and clock skew between devices over 2.4 GHz Wi-Fi. WingBeat addresses both without heap allocations or blocking locks on the audio thread:

- **Packet pacing.** Sends 5 ms stereo frames (240 frames, 960 B) at 200 packets per second over UDP sockets tagged with `IP_TOS = 0xB8` and `SO_REUSEADDR`.
- **Reorder and loss concealment.** A 32-slot reorder buffer holds late packets for up to 8 ms (`REORDER_MAX_WAIT_MS = 8`). When a missing packet expires, `ReorderBuffer` emits a decayed waveform derived from the last 64 stereo frames to preserve timeline alignment.
- **Adaptive jitter buffer.** `ReceiverDsp` tracks `max(user_delay_ms, clamp(jitter_ms * 2.5 + 4, 5, 45))` with fast attack and slow release. Manual `-5 ms` and `+5 ms` changes snap immediately.
- **Clock-drift control.** A `dt`-normalized PI controller with anti-windup drives a 4-point Catmull-Rom resampler clamped between `0.994x` and `1.006x`.
- **Click-free transitions.** A 1 ms ramp-in smooths playback start and underrun recovery. A 1 ms crossfade smooths buffer trims when backlog exceeds the target by more than 2,400 frames (50 ms).
- **Microsecond RTT telemetry.** Authenticated `WBH4` and `WBP4` packets run every 500 ms using a monotonic microsecond clock to smooth RTT and feed the RFC 3550 jitter estimator.
- **Burst-aligned playback.** `ReceiverService` aligns its reused `ShortArray` quantum to `PROPERTY_OUTPUT_FRAMES_PER_BUFFER`, rebuilds `AudioTrack` (`PERFORMANCE_MODE_LOW_LATENCY`) on `ERROR_DEAD_OBJECT` or Bluetooth route changes via `AudioDeviceCallback`, and samples `AudioTimestamp` and `underrunCount` without allocating.

## Security model

All cryptographic primitives and secret keys stay inside Rust. No key bytes cross JNI onto the JVM heap.

- **Zero-oracle mutual handshake (`WBM2`).** The sender generates an ephemeral NIST FIPS 203 `ML-KEM-768` keypair (`fips203`) inside Rust. It sends no PIN-derived tag until the receiver proves knowledge of the 6-digit PIN via `PBKDF2-HMAC-SHA256` (120,000 iterations, per-session salt), SHA-256 transcript hashing, and domain-separated `HKDF-SHA256` keys (`auth`, `audio-s2r`, `ctrl-r2s`, `ctrl-s2r`).
- **Authenticated audio and control.** Detached `ChaCha20-Poly1305` (`chacha20poly1305`, RFC 8439) protects every audio and ping packet with a pinned session ID (`expected_sid`), a 64-packet sliding anti-replay window, and one-way `HMAC-SHA256` forward key derivation (`WB-RATCHET-V3`). Replay and epoch state advance only after Poly1305 verification succeeds.
- **Memory hygiene.** Secret structs derive `ZeroizeOnDrop`. `rust/wingbeat-core` enforces `[lints.rust] unsafe_code = "forbid"` and `#![forbid(unsafe_code)]`. `rust/wingbeat-jni` uses `jni 0.22` (`EnvUnowned::with_env`) with zero `unsafe` blocks, `unsafe fn`, or raw pointers; only `#[jni::jni_mangle]` expands to `#[export_name]` for Android `System.loadLibrary`.
- **Network and device hardening.** Accepts only RFC1918 and link-local IPv4 addresses, limits each sender to one active receiver, runs a bounded 4-thread handshake pool, and locks out a peer IP for 60 seconds after 5 failed PIN attempts (`HandshakeRateLimiter`).
- **Storage and manifest flags.** Saved PINs use `AndroidKeyStore` AES-256-GCM (`SecurePrefs.kt`) with no plaintext fallback. `AndroidManifest.xml` sets `allowBackup="false"`, `fullBackupContent="false"`, `dataExtractionRules`, `usesCleartextTraffic="false"`, and `allowAudioPlaybackCapture="false"`. Bluetooth permissions are client-only (`neverForLocation` on `BLUETOOTH_SCAN` and `NEARBY_WIFI_DEVICES`). `MainActivity` and `QrScannerActivity` set `FLAG_SECURE`. QR pairing uses percent-encoded `WB2|` payloads and rejects legacy `WB1|`.

## Project layout

```text
rust/
├── Cargo.toml                              # Workspace (wingbeat-core, wingbeat-jni, fat LTO)
├── Cargo.lock
├── wingbeat-core/                          # [lints.rust] unsafe_code = "forbid"
│   ├── Cargo.toml
│   └── src/
│       ├── crypto.rs                       # ML-KEM-768, PBKDF2, HKDF, HMAC key step, AEAD
│       ├── ring.rs                         # Split-ownership lock-free SPSC stereo ring buffer
│       ├── dsp.rs                          # Adaptive jitter, PI controller, Catmull-Rom, PLC
│       ├── reorder.rs                      # Replay window, reorder buffer with PLC, jitter
│       ├── net_os.rs                       # socket2 UDP QoS, thread-priority, monotonic clocks
│       ├── engine.rs                       # SenderEngine, ReceiverEngine, ReceiverPlayer
│       └── lib.rs                          # #![forbid(unsafe_code)] and module exports
└── wingbeat-jni/                           # Safe jni 0.22 cdylib (0 unsafe blocks, fn, ptrs)
    ├── Cargo.toml
    └── src/lib.rs

app/
├── build.gradle.kts                        # Kotlin DSL, targetSdk 35, Rust cross-build, R8, Lint
├── proguard-rules.pro                      # Explicit JNI keep rules for AudioEngine
└── src/main/
    ├── AndroidManifest.xml
    ├── kotlin/com/shareaudio/offline/      # Thin Kotlin shell (AudioTrack, UI, QR, Keystore)
    └── res/                                # Adaptive icons with monochrome layer, backup rules

tests/
├── wingbeat_core.rs                        # 11 Rust unit, sync, PIN rotation, loopback tests
├── NetworkUtilsTest.kt                     # IPv4 validation, WB2| codec, PIN helpers
├── HandshakeRateLimiterTest.kt             # 5-attempt / 60 s lockout policy
└── BluetoothHelperTest.kt                  # Per-headset delay preference keys

.github/
├── assets/social-preview.png               # 1280x640 GitHub social preview banner
├── checks.sh                               # Shared local and CI verification script
├── dependabot.yml                          # Alert-only Dependabot (limit 0, no branches or PRs)
├── actions/setup-rust/action.yml           # Composite action with Cargo cache
├── rulesets/owner-only-branches.json       # Admin/owner-only branch creation ruleset
├── ISSUE_TEMPLATE/
├── pull_request_template.md
└── workflows/
    ├── ci.yml                              # Hygiene, Rust checks, JVM tests, lint, debug APK
    ├── build-apk.yml                       # Release APK build and tag-based GitHub Release
    └── security.yml                        # cargo-audit on rust/Cargo.lock

gradlew / gradlew.bat                       # Gradle 8.14.9 wrapper (Linux, macOS, Windows)
gradle/wrapper/
build.gradle.kts / settings.gradle.kts
LICENSE                                     # GNU GPLv3 (GPL-3.0-only)
VERSION                                     # Semantic version (3.0.0) shared by Gradle and CI
```

## Build and verify

### Prerequisites

- JDK 17.
- Android SDK with `platforms;android-35`, `build-tools;35.0.0`, and NDK `28.2.13676358` (or set `ANDROID_HOME` / `ANDROID_NDK_HOME` or `local.properties`).
- Rust stable toolchain with `clippy`, `rustfmt`, `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`, and `i686-linux-android` targets.

All tracked paths in the project are relative. `app/build.gradle.kts` resolves `local.properties`, `CARGO_HOME`, and `WINGBEAT_KEYSTORE_PATH` relative to the repository root on Linux, macOS, and Windows.

### Linux, macOS, and Git Bash

```bash
bash .github/checks.sh hygiene
bash .github/checks.sh rust
bash .github/checks.sh rust-android
bash .github/checks.sh android-debug
bash .github/checks.sh android-release
mkdir -p dist && cp app/build/outputs/apk/release/app-release.apk dist/WingBeat.apk
"$ANDROID_HOME/build-tools/35.0.0/aapt2" dump badging dist/WingBeat.apk
```

### Windows (PowerShell)

```powershell
$env:PATH = "$env:USERPROFILE/.cargo/bin;$env:PATH"
cargo test --manifest-path rust/Cargo.toml --package wingbeat-core
cargo clippy --manifest-path rust/Cargo.toml --workspace --all-targets -- -D warnings
.\gradlew.bat testDebugUnitTest lintDebug assembleRelease
New-Item -ItemType Directory -Force -Path dist | Out-Null
Copy-Item -Force app/build/outputs/apk/release/app-release.apk dist/WingBeat.apk
& "$env:ANDROID_HOME/build-tools/35.0.0/aapt2.exe" dump badging dist/WingBeat.apk
```

### Release signing

`assembleRelease` requires a signing keystore and refuses to build unsigned or debug-signed release APKs (`assembleDebug` works locally without release signing secrets). Set these four variables locally, or configure the matching GitHub Actions secrets for `v*` tag builds:

- `WINGBEAT_KEYSTORE_PATH` (or `WINGBEAT_KEYSTORE_BASE64` in GitHub Actions)
- `WINGBEAT_KEYSTORE_PASSWORD`
- `WINGBEAT_KEY_ALIAS`
- `WINGBEAT_KEY_PASSWORD`

## CI and branch policy

- `.github/checks.sh` runs the same `hygiene`, `rust`, `rust-android`, `android-unit`, `android-lint`, `android-debug`, and `android-release` checks locally and in CI.
- All external actions in `.github/workflows/` are pinned to 40-character commit SHAs and run with `contents: read`. Only the isolated `release` job in `build-apk.yml` receives `contents: write` on `v*` tags, and it runs no repository code.
- `.github/dependabot.yml` sets `open-pull-requests-limit: 0` for `github-actions`, `gradle`, `cargo`, and `gitsubmodule`, so Dependabot reports alerts without creating branches or pull requests.
- When hosting on GitHub, import `.github/rulesets/owner-only-branches.json` under `Settings > Rules > Rulesets` to restrict branch creation to repository admins (`RepositoryRole`, `actor_id: 5`), and keep **Dependabot alerts** on with **Dependabot security updates** off.

## Compatibility

WingBeat runs on phones, foldables, cover screens, tablets, Chromebooks, and emulators from Android 8.0 (`minSdk 26`) to Android 15 (`targetSdk 35`) across all four Android ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`).

- **Android 10+ (API 29+):** full sender and receiver support, automatic `WifiNetworkSpecifier` pairing, and low-latency Wi-Fi lock.
- **Android 8.0 and 9 (API 26 to 28):** full receiver support with a guided manual Wi-Fi prompt when scanning a hotspot QR. System audio capture (`AudioPlaybackCapture`) requires Android 10 or newer.
- **All screens and input modes:** supports portrait, landscape, split-screen, ultra-compact cover screens, tablets, high font scaling, display cutouts (API 28+), keyboard and D-pad focus navigation, and TalkBack volume readouts without losing session state.
- **Audio and network fallbacks:** supports Bluetooth A2DP/BLE headsets, wired 3.5 mm headphones, and USB-C audio devices (Wi-Fi audio sharing works without Bluetooth hardware). Falls back from `PERFORMANCE_MODE_LOW_LATENCY` to standard `AudioTrack` mode if a device HAL refuses low-latency output, and filters cellular/VPN interfaces when picking local Wi-Fi or hotspot addresses.

## License

Copyright (C) 2026-2027 BFG508. WingBeat is free software licensed under the [GNU General Public License v3.0](LICENSE) (`GPL-3.0-only`). You may use, study, modify, and redistribute it under the terms of the GPLv3. Distributed modifications must stay under the same license. Provided without warranty.
