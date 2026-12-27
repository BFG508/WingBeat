## What changes and why


## Checklist

- [ ] `bash .github/checks.sh hygiene`
- [ ] `bash .github/checks.sh rust`
- [ ] `bash .github/checks.sh rust-android`
- [ ] `bash .github/checks.sh android-release` (and verify `WingBeat.apk` with `aapt2 dump badging`)
- [ ] All tests live in root `tests/` (`tests/wingbeat_core.rs`, `tests/NetworkUtilsTest.kt`)
- [ ] Zero `unsafe` code added to `rust/wingbeat-core` or `rust/wingbeat-jni`
