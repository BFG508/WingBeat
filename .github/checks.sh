#!/usr/bin/env bash
# Shared checks for WingBeat. GitHub Actions and local verification run this
# script so CI and local checks never drift apart.
# Usage: bash .github/checks.sh hygiene|rust|rust-android|android-unit|android-lint|android-debug|android-release
set -euo pipefail
cd "$(dirname "$0")/.."

if [ -n "${CARGO_HOME:-}" ]; then
  cargo_bin="$CARGO_HOME/bin"
  if command -v cygpath >/dev/null 2>&1; then
    cargo_bin="$(cygpath -u "$cargo_bin")"
  fi
  export PATH="$cargo_bin:$PATH"
fi
export PATH="$HOME/.cargo/bin:$PATH"

run_gradle() {
  if [ -x "./gradlew" ]; then
    ./gradlew "$@"
  elif [ -f "./gradlew" ]; then
    sh ./gradlew "$@"
  else
    gradle "$@"
  fi
}

hygiene() {
  local fail=0
  report() {
    if [ -n "$2" ]; then
      echo "::error::$1"
      echo "$2"
      fail=1
    fi
  }

  local tracked_bad=""
  if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    tracked_bad="$(git ls-files \
      '*.apk' '*.apks' '*.aab' '*.jks' '*.keystore' '*.p12' '*.pfx' \
      '*.pem' '*.pk8' '*.key' secrets keystore.properties signing.properties \
      local.properties '.env*' rust/target app/build dist .gradle .kotlin \
      .agents .claude .codex .gemini .hermes '*.log')"
  fi
  report "Generated or private files are tracked" "$tracked_bad"

  local personal_paths=""
  if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    personal_paths="$(git grep -nIE '(^|[^A-Za-z0-9_])(/home/|/Users/|/root/|/opt/|[A-Za-z]:[/\\]|file:///)' -- . \
      ':(exclude).github/checks.sh' ':(exclude)submodules' || true)"
  fi
  report "Absolute or personal paths found in tracked files" "$personal_paths"

  # Zero unsafe Rust invariant
  if ! grep -q 'unsafe_code = "forbid"' rust/wingbeat-core/Cargo.toml; then
    report "Missing unsafe_code = \"forbid\" in rust/wingbeat-core/Cargo.toml" "forbid lint not found"
  fi
  if ! grep -q '#!\[forbid(unsafe_code)\]' rust/wingbeat-core/src/lib.rs; then
    report "Missing #![forbid(unsafe_code)] in rust/wingbeat-core/src/lib.rs" "attribute not found"
  fi
  if ! grep -q '#!\[forbid(unsafe_code)\]' tests/wingbeat_core.rs; then
    report "Missing #![forbid(unsafe_code)] in tests/wingbeat_core.rs" "attribute not found"
  fi

  local unsafe_hits=""
  unsafe_hits="$(
    for f in rust/wingbeat-core/src/*.rs rust/wingbeat-jni/src/*.rs tests/*.rs; do
      [ -f "$f" ] || continue
      sed 's|//.*||' "$f" | grep -nE '\bunsafe\b' | sed "s|^|$f:|" || true
    done
  )"
  report "Unsafe keyword found in Rust source or test code" "$unsafe_hits"

  # Root tests/ invariant
  if [ -d app/src/test ]; then
    report "Tests must live in root tests/, not app/src/test/" "app/src/test directory exists"
  fi
  local inline_tests=""
  inline_tests="$(grep -rnE 'cfg\(test\)|#\[test\]' rust/wingbeat-core/src rust/wingbeat-jni/src || true)"
  report "Inline Rust tests found under rust/; move them to root tests/" "$inline_tests"

  # AndroidManifest security invariants
  local manifest="app/src/main/AndroidManifest.xml"
  for attr in \
    'android:allowBackup="false"' \
    'android:fullBackupContent="false"' \
    'android:usesCleartextTraffic="false"' \
    'android:allowAudioPlaybackCapture="false"'; do
    if ! grep -q "$attr" "$manifest"; then
      report "Missing security attribute in AndroidManifest.xml" "$attr"
    fi
  done
  if ! grep -E 'BLUETOOTH_SCAN' "$manifest" | grep -q 'neverForLocation'; then
    report "BLUETOOTH_SCAN must include neverForLocation in AndroidManifest.xml" "missing neverForLocation"
  fi

  # Dependabot no-branch guard
  local dep=".github/dependabot.yml"
  if [ ! -f "$dep" ]; then
    report "Missing .github/dependabot.yml" "$dep not found"
  else
    local zero_limits bad_limits
    zero_limits="$(grep -cE '^[[:space:]]*open-pull-requests-limit:[[:space:]]*0([[:space:]]|$)' "$dep" || true)"
    bad_limits="$(grep -nE '^[[:space:]]*open-pull-requests-limit:' "$dep" \
      | grep -vE 'open-pull-requests-limit:[[:space:]]*0([[:space:]]|$)' || true)"
    if [ "${zero_limits:-0}" -lt 1 ]; then
      report "Dependabot must set open-pull-requests-limit: 0" "no zero-limit entries found in $dep"
    fi
    report "Dependabot must not allow automatic PRs/branches (limit must be 0)" "$bad_limits"
  fi

  # Ruleset JSON validation
  local ruleset=".github/rulesets/owner-only-branches.json"
  if [ ! -f "$ruleset" ]; then
    report "Missing owner-only branch ruleset" "$ruleset not found"
  elif command -v python3 >/dev/null 2>&1 && python3 -c "import sys" >/dev/null 2>&1; then
    if ! python3 -m json.tool "$ruleset" >/dev/null 2>&1; then
      report "Invalid JSON in $ruleset" "python3 -m json.tool failed"
    fi
  elif command -v python >/dev/null 2>&1 && python -c "import sys" >/dev/null 2>&1; then
    if ! python -m json.tool "$ruleset" >/dev/null 2>&1; then
      report "Invalid JSON in $ruleset" "python -m json.tool failed"
    fi
  elif command -v node >/dev/null 2>&1; then
    if ! node -e "JSON.parse(require('fs').readFileSync('$ruleset','utf8'))" >/dev/null 2>&1; then
      report "Invalid JSON in $ruleset" "JSON.parse failed"
    fi
  fi

  # Version consistency check
  if [ ! -f VERSION ]; then
    report "Missing root VERSION file" "VERSION not found"
  else
    local app_ver
    app_ver="$(tr -d '\r\n' < VERSION)"
    if ! printf '%s\n' "$app_ver" | grep -qE '^[0-9]+\.[0-9]+\.[0-9]+$'; then
      report "VERSION must follow MAJOR.MINOR.PATCH" "found '$app_ver'"
    else
      for cargo_toml in rust/wingbeat-core/Cargo.toml rust/wingbeat-jni/Cargo.toml; do
        if ! grep -qE "^version = \"${app_ver}\"\$" "$cargo_toml"; then
          report "Version mismatch in $cargo_toml" "expected version = \"$app_ver\""
        fi
      done
    fi
  fi

  # Whitespace and conflict markers
  if git rev-parse --verify HEAD >/dev/null 2>&1; then
    report "Whitespace errors or conflict markers in HEAD" \
      "$(git diff --check "$(git hash-object -t tree /dev/null)" HEAD || true)"
  fi
  report "Whitespace errors or conflict markers in working tree" \
    "$(git diff --check || true)"

  test "$fail" -eq 0
  echo "Hygiene checks passed."
}

rust() {
  cargo fmt --manifest-path rust/Cargo.toml --all -- --check
  cargo clippy --manifest-path rust/Cargo.toml --workspace --locked --all-targets -- -D warnings
  cargo test --manifest-path rust/Cargo.toml --package wingbeat-core --locked
}

rust_android() {
  cargo clippy --manifest-path rust/Cargo.toml --package wingbeat-jni --locked --target aarch64-linux-android -- -D warnings
  cargo clippy --manifest-path rust/Cargo.toml --package wingbeat-jni --locked --target armv7-linux-androideabi -- -D warnings
  cargo clippy --manifest-path rust/Cargo.toml --package wingbeat-jni --locked --target x86_64-linux-android -- -D warnings
  cargo clippy --manifest-path rust/Cargo.toml --package wingbeat-jni --locked --target i686-linux-android -- -D warnings
}

android_unit() {
  run_gradle testDebugUnitTest --no-daemon --stacktrace
}

android_lint() {
  run_gradle lintDebug --no-daemon --stacktrace
}

android_debug() {
  run_gradle testDebugUnitTest lintDebug assembleDebug --no-daemon --stacktrace
}

android_release() {
  run_gradle testDebugUnitTest assembleRelease --no-daemon --stacktrace
}

case "${1:-}" in
  hygiene) hygiene ;;
  rust) rust ;;
  rust-android) rust_android ;;
  android-unit) android_unit ;;
  android-lint) android_lint ;;
  android-debug) android_debug ;;
  android-release) android_release ;;
  *)
    echo "Usage: bash .github/checks.sh hygiene|rust|rust-android|android-unit|android-lint|android-debug|android-release" >&2
    exit 1
    ;;
esac
