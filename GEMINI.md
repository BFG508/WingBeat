# GEMINI.md

Follow [AGENTS.md](./AGENTS.md) as the source of truth for **WingBeat** (`com.shareaudio.offline`, `v3.0`).

## Gemini Working Rules

- **Zero `unsafe` Core:** Keep `[lints.rust] unsafe_code = "forbid"` and `#![forbid(unsafe_code)]` on `rust/wingbeat-core`, and keep `rust/wingbeat-jni` free of any `unsafe` blocks, `unsafe fn`, or raw pointers (only `#[jni::jni_mangle]` for Android `cdylib` symbol export).
- **Performance & Real-Time Audio:** Reuse capture (`ByteArray`) and playback (`ShortArray`) buffers; keep `ReceiverPlayer::render` zero-allocation, lock-free on the SPSC ring, and panic-free.
- **Post-Quantum & Cybersecurity:** Keep **ML-KEM-768** (`fips203`), `WBM2` zero-oracle mutual handshake, HKDF domain-separated keys, **ChaCha20-Poly1305** AEAD (`chacha20poly1305`), 120k PBKDF2, HMAC-SHA256 ratchet, and `ZeroizeOnDrop` inside **Rust** (zero keys on JVM heap), plus `SecurePrefs` Android Keystore storage, private-IPv4-only enforcement, 1-receiver lock, `FLAG_SECURE`, and client-only Bluetooth permissions.
- **UI & Branding:** Keep the 4-button minimalist Altair purple Kotlin UI with animated unfolding `WingsView`, accessible `48dp` vertical volume bars, and adaptive icons (`ic_launcher_bg` `#16052E`).
- **Root `tests/`:** Keep all Rust and Kotlin JVM tests in root `tests/`; do not add `app/src/test/` or inline `#[cfg(test)]` modules in `rust/`.
- **Cross-Platform & Relative Paths:** Never hardcode absolute paths; use `./gradlew` (Linux/macOS/Git Bash) or `.\gradlew.bat` (Windows); release APK output is `dist/WingBeat.apk`.
- **Build & Verify:** Run `bash .github/checks.sh hygiene`, `bash .github/checks.sh rust`, `bash .github/checks.sh rust-android`, `./gradlew testDebugUnitTest lintDebug assembleRelease` (or `.\gradlew.bat`) with R8 enabled, and verify `dist/WingBeat.apk` via `aapt2 dump badging`.
