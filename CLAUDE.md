# CLAUDE.md

Refer to [AGENTS.md](./AGENTS.md) for the full architecture, build instructions, and invariants of **WingBeat** (`com.shareaudio.offline`, `v3.0`).

## Claude Code Working Rules

- **Safe Rust Workspace:** `rust/wingbeat-core` enforces `[lints.rust] unsafe_code = "forbid"` and `#![forbid(unsafe_code)]` (ML-KEM-768 `fips203`, PBKDF2 120k, HKDF-SHA256, HMAC-SHA256 ratchet, `chacha20poly1305`, split SPSC ring, 32-slot reorder buffer, PI Catmull-Rom DSP, `socket2` QoS UDP, `thread-priority`). `rust/wingbeat-jni` uses `jni 0.22` with zero `unsafe` blocks/`fn`/raw pointers (only `#[jni::jni_mangle]` for JNI symbol export).
- **Thin Kotlin Shell:** `AudioEngine.kt`, `SecurePrefs.kt`, `NetworkUtils.kt`, `HandshakeRateLimiter.kt`, `BluetoothHelper.kt`, `InstructionsDialog.kt`, `SenderService.kt`, `ReceiverService.kt` (burst-aligned low-latency `AudioTrack`), `WingBeatViews.kt`, `MainActivity.kt`, `QrScannerActivity.kt` (zero BouncyCastle, zero secret keys on JVM heap, `targetSdk 35`, `*.gradle.kts`).
- **Non-Negotiable Security:** Maintain `FLAG_SECURE`, `allowBackup="false"`, `fullBackupContent="false"`, `dataExtractionRules`, `usesCleartextTraffic="false"`, `allowAudioPlaybackCapture="false"`, client-only Bluetooth permissions, zero-oracle `WBM2` mutual handshake, `AndroidKeyStore` PIN storage, and private-IPv4-only checks.
- **Root `tests/`:** Keep all Rust and Kotlin JVM tests in root `tests/`; do not add `app/src/test/` or inline `#[cfg(test)]` modules in `rust/`.
- **Cross-Platform & Relative Paths:** Never hardcode absolute paths; use `./gradlew` (Linux/macOS/Git Bash) or `.\gradlew.bat` (Windows).
- **Always Verify:** Run `bash .github/checks.sh hygiene`, `bash .github/checks.sh rust`, `bash .github/checks.sh rust-android`, `./gradlew testDebugUnitTest lintDebug assembleRelease` (or `.\gradlew.bat`), and check `dist/WingBeat.apk` with `aapt2 dump badging`.
