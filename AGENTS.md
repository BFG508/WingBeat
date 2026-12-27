# AGENTS.md — WingBeat Repository Guide

This file is the canonical reference for AI coding agents working in WingBeat.

## Project Overview

**WingBeat** (`com.shareaudio.offline`, `minSdk 26` receiver / API `29+` sender, `targetSdk 35`, `v3.0`) is a 100% offline Android app (**Kotlin + safe Rust workspace**) that shares playback audio between two phones over local Wi-Fi / Hotspot using:
- **Handshake (`WBM2`) & Cryptography (100% safe Rust, zero BouncyCastle, zero keys on JVM heap):** Post-Quantum **NIST FIPS 203 ML-KEM-768** (`fips203`), zero-oracle mutual authentication with a 6-digit PIN (`pbkdf2` HMAC-SHA256, 120,000 iterations, per-session salt), transcript-bound SHA-256 hash, HKDF-SHA256 domain-separated keys (`auth`, `audio-s2r`, `ctrl-r2s`, `ctrl-s2r`), and HMAC-SHA256 forward ratchet (`WB-RATCHET-V3`). All secret types use `ZeroizeOnDrop`.
- **Audio & Control Hot Path:** `rust/wingbeat-core` (`[lints.rust] unsafe_code = "forbid"` + `#![forbid(unsafe_code)]`) runs the split-ownership lock-free SPSC stereo ring buffer (`StereoProducer`/`StereoConsumer`, non-cloneable), 32-slot reorder buffer with timeline-preserving PLC concealment, 64-packet sliding anti-replay window, adaptive jitter-aware `dt`-normalized PI clock-drift controller with 4-point Cubic Hermite (Catmull-Rom) resampling, click-free 1 ms ramp-in & overflow crossfade, active microsecond RTT ping-pong (`WBH4`/`WBP4`, 500 ms interval), UDP QoS sockets (`socket2`, `IP_TOS = 0xB8`), thread priority (`thread-priority`), and **RFC 8439 ChaCha20-Poly1305** (`chacha20poly1305`). Audio uses 5 ms stereo packets (`960 B`, 200 pkt/s) and Kotlin `AudioTrack` (`PERFORMANCE_MODE_LOW_LATENCY`, burst-aligned quantum, automatic route recovery via `AudioDeviceCallback`, `AudioTimestamp` + underrun telemetry).
- **JNI Bridge (`rust/wingbeat-jni`):** Minimal `cdylib` (`libwingbeat.so`) using safe `jni = "0.22.5"` (`EnvUnowned::with_env`). Zero `unsafe` blocks, `unsafe fn`, or raw pointers exist in the crate; only `#[jni::jni_mangle]` expands to `#[export_name]` as required by Android `System.loadLibrary`.
- **UI:** Pure framework programmatic Bento UI in Kotlin (`MainActivity.kt`, `WingBeatViews.kt`, `QrScannerActivity.kt`) with an Altair purple palette (`#0B0814`, `#141022`, `#7C3AED`), zero AndroidX or XML layout dependencies.
- **Skills & Submodules:** Same setup as Altair — shallow Git submodules in `vendor/` (`.gitmodules`: `cursor-plugins`, `unslop-ui`, `unslop-anything`), linked via local junctions in `.agents/skills/` and `.claude/skills/` (both gitignored).

## Key Files

- `rust/Cargo.toml` — Cargo workspace (`wingbeat-core` + `wingbeat-jni`, `opt-level = 3`, `lto = "fat"`, `panic = "abort"`, `strip = "symbols"`).
- `rust/wingbeat-core/Cargo.toml` — Enforces `[lints.rust] unsafe_code = "forbid"` and wires `[[test]]` to `../../tests/wingbeat_core.rs`.
- `rust/wingbeat-core/src/crypto.rs` — ML-KEM-768 (`fips203`), PBKDF2 (120k), HKDF-SHA256, SHA-256 transcript, constant-time HMAC, HMAC-SHA256 epoch ratchet, zero-alloc ChaCha20-Poly1305.
- `rust/wingbeat-core/src/ring.rs` — Compile-time SPSC lock-free stereo ring buffer (`StereoProducer` / `StereoConsumer`).
- `rust/wingbeat-core/src/dsp.rs` — True PI clock-drift controller, 4-point Catmull-Rom resampler, click-free fade-in, soft PLC underrun concealment, RMS dB meter.
- `rust/wingbeat-core/src/reorder.rs` — 64-packet sliding anti-replay window, 32-slot reorder buffer, RFC 3550 jitter estimator, verify-before-commit epoch ratchet.
- `rust/wingbeat-core/src/net_os.rs` — Safe `socket2` UDP QoS (`SO_REUSEADDR` + `IP_TOS = 0xB8`), `thread-priority` boost, monotonic clock.
- `rust/wingbeat-core/src/engine.rs` — `SenderEngine`, `ReceiverEngine`, and lock-isolated `ReceiverPlayer` state machines.
- `rust/wingbeat-core/src/lib.rs` — `#![forbid(unsafe_code)]` and module exports only.
- `rust/wingbeat-jni/src/lib.rs` — Safe `jni 0.22` bridge (`0` `unsafe` blocks/`fn`/raw pointers; `#[jni::jni_mangle]` export only).
- `app/build.gradle.kts` — Kotlin DSL Gradle build (`targetSdk 35`, Kotlin `2.0.21`), cross-platform (Linux/Windows/macOS) Cargo/SDK/NDK discovery, `buildRustLibs` building `wingbeat-jni` for all 4 Android ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) with 16 KB page alignment, mandatory relative/absolute `WINGBEAT_KEYSTORE_*` release signing (`verifyReleaseSigning`), R8 release shrinking, Android Lint (`abortOnError = true`, `warningsAsErrors = true`), zero C++/CMake/BouncyCastle.
- `gradlew`, `gradlew.bat`, `gradle/wrapper/` — Official Gradle `8.14.9` wrapper so builds run identically on Linux, macOS, and Windows.
- `app/proguard-rules.pro` — Explicit JNI keep rules for `AudioEngine`.
- `app/src/main/kotlin/com/shareaudio/offline/SecurePrefs.kt` — Hardware-backed `AndroidKeyStore` AES-256-GCM storage for saved PINs.
- `app/src/main/kotlin/com/shareaudio/offline/NetworkUtils.kt` — Strict RFC1918/link-local IPv4 validation, `ConnectivityManager` gateway discovery, PIN helpers, percent-encoded `WB2|` QR codec.
- `app/src/main/kotlin/com/shareaudio/offline/AudioEngine.kt` — JNI bridge to `libwingbeat.so` and foreground notification builder.
- `app/src/main/kotlin/com/shareaudio/offline/HandshakeRateLimiter.kt` — Thread-safe 5-attempt / 60 s per-IP lockout limiter for `WBM2`.
- `app/src/main/kotlin/com/shareaudio/offline/BluetoothHelper.kt` — Client-side Bluetooth routing/detection and per-headset calibrated delay persistence.
- `app/src/main/kotlin/com/shareaudio/offline/InstructionsDialog.kt` — Styled `AlertDialog` helpers and `Instrucciones` dialog.
- `app/src/main/kotlin/com/shareaudio/offline/SenderService.kt` — `MediaProjection` capture service, bounded concurrent `WBM2` handshake server, reused `ByteArray` capture buffer.
- `app/src/main/kotlin/com/shareaudio/offline/ReceiverService.kt` — Interruptible `WBM2` client, `WifiNetworkSpecifier` auto-connect, burst-aligned low-latency `AudioTrack` playback loop with route-change recovery & underrun telemetry.
- `app/src/main/kotlin/com/shareaudio/offline/WingBeatViews.kt` — `AltairTheme`, zero-allocation `WingsView`, accessible `48dp` `VerticalVolumeBar`, Canvas icon views.
- `app/src/main/kotlin/com/shareaudio/offline/MainActivity.kt` — Responsive Altair purple UI (all screen sizes including ultra-compact cover screens, high font scale, orientations, cutouts, multi-window, keyboard/D-pad), `WindowInsets` (API 26+), `AudioDeviceCallback`, PIN rotation, per-headset delay loading.
- `app/src/main/kotlin/com/shareaudio/offline/QrScannerActivity.kt` — Orientation-aware Camera2 QR scanner (`SessionConfiguration` API 28+ / legacy fallback API 26–27), reusable Y-plane buffer, display-cutout insets, AF fallback, responsive viewfinder overlay, torch toggle.
- `tests/wingbeat_core.rs` — Rust `#![forbid(unsafe_code)]` unit & loopback integration tests for `wingbeat-core`.
- `tests/NetworkUtilsTest.kt`, `tests/HandshakeRateLimiterTest.kt`, `tests/BluetoothHelperTest.kt` — JVM unit tests under root `tests/`.
- `.github/checks.sh` — Shared CI and local verification script (`hygiene`, `rust`, `rust-android`, `android-unit`, `android-lint`, `android-debug`, `android-release`).
- `.github/dependabot.yml` — Alert-only Dependabot config (`open-pull-requests-limit: 0` for `github-actions`, `gradle`, `cargo`, `gitsubmodule`) so Dependabot never creates branches or PRs.
- `.github/rulesets/owner-only-branches.json` — GitHub Repository Ruleset restricting branch creation to repository admins/owners (`RepositoryRole` `actor_id: 5`).
- `.github/actions/setup-rust/action.yml` — Composite action installing stable Rust (`clippy`, `rustfmt`, optional Android targets) with Cargo caching.
- `.github/workflows/` — SHA-pinned workflows (`ci.yml`, `build-apk.yml`, `security.yml`) with least-privilege permissions.

## Build & Verification Commands

- **Windows (PowerShell, run from repo root):**
  ```powershell
  $env:PATH = "$env:USERPROFILE/.cargo/bin;$env:PATH"
  cargo test --manifest-path rust/Cargo.toml --package wingbeat-core
  cargo clippy --manifest-path rust/Cargo.toml --workspace --all-targets -- -D warnings
  .\gradlew.bat testDebugUnitTest lintDebug assembleRelease
  New-Item -ItemType Directory -Force -Path dist | Out-Null
  Copy-Item -Force app/build/outputs/apk/release/app-release.apk dist/WingBeat.apk
  & "$env:ANDROID_HOME/build-tools/35.0.0/aapt2.exe" dump badging dist/WingBeat.apk
  ```
- **Linux / macOS / Git Bash (same checks as CI):**
  ```bash
  bash .github/checks.sh hygiene
  bash .github/checks.sh rust
  bash .github/checks.sh rust-android
  bash .github/checks.sh android-debug
  bash .github/checks.sh android-release
  mkdir -p dist && cp app/build/outputs/apk/release/app-release.apk dist/WingBeat.apk
  $ANDROID_HOME/build-tools/35.0.0/aapt2 dump badging dist/WingBeat.apk
  ```

## Critical Invariants & Pitfalls

1. **Android 14+ MediaProjection:** In `SenderService.onStartCommand`, `AudioEngine.startFg(..., ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` **must** be called before `getMediaProjection(code, data)`.
2. **NO `unsafe` Rust Code:** Keep `[lints.rust] unsafe_code = "forbid"` and `#![forbid(unsafe_code)]` on `wingbeat-core`. Keep `wingbeat-jni` free of any `unsafe` blocks, `unsafe fn`, or raw pointers (only `#[jni::jni_mangle]` is allowed because `rustc` requires `#[export_name]` for JNI `cdylib` symbol lookup).
3. **Real-Time Audio Thread:** Keep `pcmBuf` reused in `SenderService` and `pcmShorts` reused in `ReceiverService`. Never allocate heap memory, log, panic, or take blocking locks inside `ReceiverPlayer::render`. Keep `StereoProducer` / `StereoConsumer` split ownership intact.
4. **Socket Binding:** Always set `SO_REUSEADDR` before `bind()` on every TCP/UDP socket.
5. **Security Hardening:**
   - Only client-side Bluetooth permissions (`BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN` with `neverForLocation`) are allowed for UI device listing/toggle; never open Bluetooth server sockets or RFCOMM listeners. `CAMERA` is used solely for offline QR pairing (`QrScannerActivity`).
   - Keep `allowBackup="false"`, `fullBackupContent="false"`, `usesCleartextTraffic="false"`, `allowAudioPlaybackCapture="false"`, and `FLAG_SECURE` on `MainActivity` and `QrScannerActivity`.
   - Keep `isPrivateIp(...)` checks on all network inputs/peers, `MAX_RECEIVERS = 1`, 5-attempt 60s lockout, zero-oracle `WBM2` handshake, and zero secret keys on the JVM heap.
   - Commit ratchet and replay state ONLY after Poly1305 verification succeeds.
   - Never store plaintext PINs in `SharedPreferences`.
6. **UI Theme & Wings:** Preserve the 4-button Altair purple UI (`#0B0814` background, `#141022` cards, `#7C3AED`–`#8B5CF6` accents), folded-by-default animated wings (`WingsView`), vertical volume bars, and full-width bottom `Instrucciones` button.
7. **Root `tests/` Directory:** Keep all Rust and Kotlin JVM tests under root `tests/` (`tests/wingbeat_core.rs`, `tests/NetworkUtilsTest.kt`). Do not add `app/src/test/` or inline `#[cfg(test)]` modules inside `rust/`.
8. **Dependabot No-Branch Policy:** Keep `open-pull-requests-limit: 0` on every ecosystem in `.github/dependabot.yml` so Dependabot never creates branches or PRs automatically. Pair with `.github/rulesets/owner-only-branches.json` on GitHub.
9. **Relative Paths & Cross-Platform (Linux + Windows):** Never hardcode absolute filesystem paths in tracked files. Use `./gradlew` (Linux/macOS/Git Bash), `.\gradlew.bat` (Windows), forward slashes `/` in scripts/docs/configs, and resolve optional `local.properties` / `WINGBEAT_KEYSTORE_PATH` relative to the repo root.
