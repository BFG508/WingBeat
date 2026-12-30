# AI.md

Read [AGENTS.md](./AGENTS.md) first for the complete architecture, build commands, and security invariants of **WingBeat** (`v3.0`).

## Quick Summary for AI Assistants

- **Stack:** Safe **Rust workspace** (`rust/wingbeat-core` with `#![forbid(unsafe_code)]` + `[lints.rust] unsafe_code = "forbid"`, and minimal `rust/wingbeat-jni` using `jni 0.22` with zero `unsafe` blocks/`fn`/raw pointers — only `#[jni::jni_mangle]` required for Android `cdylib` exports) + thin **Kotlin** Android shell (`2.0.21`, Kotlin DSL `*.gradle.kts`, SDK 26–35 receiver / 29–35 sender, low-latency `AudioTrack`, adaptive jitter sync, no AndroidX, no C++, no CMake, no BouncyCastle).
- **Skills & Submodules:** The three Unslop guides (`unslop`, `unslop-anything`, `unslop-ui`) are tracked as shallow Git submodules in `submodules/skills/` (`.gitmodules`) and linked via local junctions in `.agents/skills/` and `.claude/skills/` (gitignored).
- **Tests & CI:** All Rust and Kotlin JVM tests live in root `tests/`. Shared CI checks live in `.github/checks.sh` (includes `lintDebug`); `.github/dependabot.yml` uses `open-pull-requests-limit: 0` (alert-only, never creates branches/PRs).
- **Cross-Platform & Relative Paths:** Use relative paths everywhere (never hardcode absolute filesystem paths). Build via `./gradlew` (Linux/macOS/Git Bash) or `.\gradlew.bat` (Windows); release APK output is `dist/WingBeat.apk`.
- **Verification:** Always run `bash .github/checks.sh hygiene`, `bash .github/checks.sh rust`, `bash .github/checks.sh rust-android`, `./gradlew testDebugUnitTest lintDebug assembleRelease` (or `.\gradlew.bat`), and `aapt2 dump badging dist/WingBeat.apk` after changes.

## Optional interface skills

Use these guides when they fit the task. Follow this project's language,
visual identity and platform conventions.

- For labels, instructions and error messages, read
  `submodules/skills/taste-skill/skills/taste-copywriting/SKILL.md`.
- For interaction feedback, spacing and motion, read
  `submodules/skills/make-interfaces-feel-better/skills/make-interfaces-feel-better/SKILL.md`.
- For web layouts, typography and visual hierarchy, read
  `submodules/skills/demolab/skills/gemini-frontend-design/SKILL.md`.

Fetch the pinned guides with `git submodule update --init --depth 1 -- submodules/skills`.
